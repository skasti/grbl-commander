package no.grblcommander.machine.session

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import no.grblcommander.machine.firmware.FirmwareInfo
import no.grblcommander.machine.firmware.MutableFirmwareInfo
import no.grblcommander.machine.protocol.*
import no.grblcommander.machine.session.MachineSnapshot.Connection
import no.grblcommander.machine.transport.MachineTransport
import java.io.IOException
import java.time.Instant
import java.util.*
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlin.time.toJavaDuration
import java.time.Duration as JavaDuration

private val HANDSHAKE_POLL_INTERVAL = 150.milliseconds
private val ADMISSION_STATUS_MAX_AGE = 3.seconds.toJavaDuration()
private val STOP_STATUS_MAX_AGE = 3.seconds

/** One transport, one reader, one normal command in flight, no automatic replay. */
class GrblMachineSession(
    private val transport: MachineTransport,
    parentScope: CoroutineScope,
    private val handshakeTimeout: Duration = 5.seconds,
    private val commandTimeout: Duration = 5.seconds,
    communicationBufferCapacity: Int = 256,
) : MachineSession {
    init {
        require(handshakeTimeout.isFinite() && handshakeTimeout.isPositive())
        require(commandTimeout.isFinite() && commandTimeout.isPositive())
    }

    private class Pending {
        val response = CompletableDeferred<CommandAcknowledgment>()
        val lines = mutableListOf<String>()
        var transmissionStarted = false
        var abandoned = false
    }

    private class ResetAttempt(val alarmCodeBeforeReset: Int? = null) {
        var invalidated = false
        var writeStarted = false
        var bannerReportSequence: Long? = null
        var abandoned = false
    }

    private class StopAttempt(val previouslyUncertain: Boolean) {
        var writeStarted = false
        var writeCompleted = false
        var feedbackSequence: Long? = null
        var interrupted = false
        val confirmed get() = writeCompleted && feedbackSequence != null && !interrupted
    }

    private val gate = Any()
    private val started = AtomicBoolean()
    private val owner = SupervisorJob(parentScope.coroutineContext[Job])
    private val scope = CoroutineScope(parentScope.coroutineContext + owner + Dispatchers.IO)
    private val mutableState = MutableStateFlow(MachineSnapshot())
    override val state = mutableState.asStateFlow()
    private val currentFirmwareInfo = MutableFirmwareInfo()
    override val firmwareInfo: FirmwareInfo get() = synchronized(gate) { currentFirmwareInfo.snapshot() }
    private val traffic = CommunicationEvents(communicationBufferCapacity)
    override val communication = traffic.events
    override val recentCommunication: List<CommunicationEvent> get() = traffic.recent
    override val droppedCommunicationEvents = traffic.dropped
    private val normalCommands = Mutex()
    private val statusQueries = Mutex()
    private val writes = Mutex()
    private val reads = Mutex()
    private val decoder = GrblLineDecoder()
    // All lease state is guarded by gate. A normal read owns reads through decoding.
    private var acquiringLease = false
    private var probingLease = false
    private var transportLease: Lease? = null
    private var leaseGeneration = 0L
    private var leaseRecoveryRequired = false
    private var pending: Pending? = null
    @Volatile private var commandEpoch = 0L
    private var blockingAlarmLatched = false
    private var resetClearedAlarmCode: Int? = null
    private var resetBoundaryEstablished = false
    private var unownedAcknowledgment = false
    private var resetAttempt: ResetAttempt? = null
    private var stopAttempt: StopAttempt? = null
    private var stopRecoveryRequired = false
    private var grblHalIdentified = false
    private val alarmDescriptions = mutableMapOf<Int, String>()

    init {
        owner.invokeOnCompletion { cause ->
            terminate(cause ?: IOException("Session owner stopped"), Connection.CLOSED)
        }
    }

    override suspend fun connect() {
        check(started.compareAndSet(false, true)) { "Session is one-shot" }
        synchronized(gate) {
            check(!terminal()) { "Session closed" }
            mutableState.value = MachineSnapshot(connection = Connection.CONNECTING)
        }
        try {
            withTimeout(handshakeTimeout) {
                transport.connect()
                scope.launch { readLoop() }
                // Query reports rather than assuming a banner or resetting a running machine.
                while (true) {
                    writes.withLock {
                        synchronized(gate) { checkUsable(allowConnecting = true) }
                        writeObserved(byteArrayOf(RealtimeCommand.STATUS_QUERY.byte), CommunicationEvent.Category.STATUS)
                    }
                    withTimeoutOrNull(HANDSHAKE_POLL_INTERVAL) {
                        state.first { it.status != null || isTerminal(it.connection) }
                    }
                    val ready = synchronized(gate) {
                        checkUsable(allowConnecting = true)
                        if (state.value.status != null) {
                            mutableState.value = state.value.copy(connection = Connection.CONNECTED)
                            true
                        } else false
                    }
                    if (ready) break
                }
            }
        } catch (error: Throwable) {
            terminate(error)
            throw error
        }
    }

    override val normalCommandEpoch: Long get() = commandEpoch

    override suspend fun executeLine(command: String): CommandAcknowledgment =
        executeLineAtEpoch(command, expectedEpoch = null)

    override suspend fun executeLine(
        command: String,
        expectedEpoch: Long,
        onUncertainWrite: () -> Unit,
        onSent: () -> Unit,
    ): CommandAcknowledgment = executeLineAtEpoch(command, expectedEpoch, onUncertainWrite, onSent)

    private suspend fun executeLineAtEpoch(
        command: String,
        expectedEpoch: Long?,
        onUncertainWrite: () -> Unit = {},
        onSent: () -> Unit = {},
    ): CommandAcknowledgment {
        val bytes = GrblProtocol.encodeCommand(command)
        val epoch = synchronized(gate) {
            checkNormalCommands()
            expectedEpoch ?: commandEpoch
        }
        return normalCommands.withLock {
            val request = Pending()
            var locallyRejected = false
            try {
                withTimeout(commandTimeout) {
                    writes.withLock {
                        currentCoroutineContext().ensureActive()
                        synchronized(gate) {
                            checkNormalCommands()
                            if (epoch != commandEpoch) {
                                throw CommandCorrelationException("Line invalidated before transmission")
                            }
                            pending = request
                            request.transmissionStarted = true
                        }
                        try {
                            writeObserved(bytes, CommunicationEvent.Category.COMMAND)
                        } catch (error: Throwable) {
                            locallyRejected = error is IllegalArgumentException
                            if (!locallyRejected) onUncertainWrite()
                            throw error
                        }
                        onSent()
                    }
                    request.response.await()
                }
            } catch (error: Throwable) {
                if (!transport.isConnected) terminate(error)
                else synchronized(gate) { abandon(request, error, knownNotSent = locallyRejected) }
                throw error
            }
        }
    }

    override suspend fun sendRealtime(command: RealtimeCommand): RealtimeOutcome = when (command) {
        RealtimeCommand.SOFT_RESET -> reset()
        RealtimeCommand.FEED_HOLD -> feedHold()
        RealtimeCommand.CYCLE_START -> cycleStart()
        RealtimeCommand.STATUS_QUERY, RealtimeCommand.STATUS_QUERY_ALL -> writeRealtime(command)
    }

    override suspend fun feedHold(): RealtimeOutcome = writeRealtime(RealtimeCommand.FEED_HOLD)

    override suspend fun cycleStart(): RealtimeOutcome =
        writeRealtime(RealtimeCommand.CYCLE_START) { snapshot ->
            val controllerState = snapshot.status?.state
            val holdComplete = controllerState?.type == ControllerStateType.HOLD && controllerState.code == 0
            val idle = controllerState?.type == ControllerStateType.IDLE
            val age = snapshot.reportedAt?.let { JavaDuration.between(it, Instant.now()) }
            val fresh = age != null && !age.isNegative && age <= ADMISSION_STATUS_MAX_AGE
            check(snapshot.normalCommandsSynchronized && !snapshot.resetInProgress && !snapshot.resetRequired &&
                snapshot.alarmCode == null && fresh && (holdComplete || idle)) {
                "Cycle Start requires eligible fresh Idle or Hold:0"
            }
        }

    private suspend fun writeRealtime(
        command: RealtimeCommand,
        checkProtocol: (MachineSnapshot) -> Unit = {},
    ): RealtimeOutcome {
        val generation = synchronized(gate) {
            val unavailable = leaseUnavailable()
            if (unavailable != null) return RealtimeOutcome.Unavailable(unavailable)
            if (leaseRecoveryRequired && command != RealtimeCommand.STATUS_QUERY &&
                command != RealtimeCommand.STATUS_QUERY_ALL
            ) return RealtimeOutcome.Unavailable("Transport lease recovery requires explicit reset")
            leaseGeneration
        }
        var attempted = false
        try {
            return writes.withLock {
                currentCoroutineContext().ensureActive()
                synchronized(gate) {
                    checkUsable()
                    checkLeaseGeneration(generation)
                    checkProtocol(state.value)
                }
                attempted = true
                writeObserved(byteArrayOf(command.byte), if (command == RealtimeCommand.STATUS_QUERY ||
                    command == RealtimeCommand.STATUS_QUERY_ALL) CommunicationEvent.Category.STATUS else CommunicationEvent.Category.REALTIME)
                synchronized(gate) {
                    val snapshot = state.value
                    mutableState.value = snapshot.copy(lastRealtimeFailure = null)
                    snapshot.realtimeSuccess()
                }
            }
        } catch (error: Exception) {
            if (attempted) {
                if (!transport.isConnected) terminate(error)
                else recordRealtimeFailure("$command", error)
            }
            currentCoroutineContext().ensureActive()
            if (error is CancellationException) throw error
            return error.realtimeFailure(attempted && error !is IllegalArgumentException)
        }
    }

    private fun MachineSnapshot.realtimeSuccess() =
        RealtimeOutcome.Success(status, reportSequence, commandEpoch)

    private fun Exception.realtimeFailure(mayHaveBeenSent: Boolean): RealtimeOutcome {
        val reason = message ?: javaClass.simpleName
        return if (mayHaveBeenSent) RealtimeOutcome.Unconfirmed(reason, this)
        else RealtimeOutcome.Unavailable(reason, this)
    }

    override suspend fun reset(): RealtimeOutcome {
        currentCoroutineContext().ensureActive()
        val (attempt, previous) = synchronized(gate) {
            val connection = state.value.connection
            if (connection != Connection.CONNECTED) return RealtimeOutcome.Unavailable("Session is $connection")
            leaseUnavailable()?.let { return RealtimeOutcome.Unavailable(it) }
            if (stopAttempt != null) return RealtimeOutcome.Unavailable("Stop is in progress")
            if (resetAttempt?.abandoned == false) return RealtimeOutcome.Unavailable("Reset already in progress")
            val previous = resetAttempt
            val accepted = ResetAttempt(state.value.alarmCode)
            resetAttempt = accepted
            invalidateForReset(accepted)
            accepted to previous
        }
        var writeCompleted = false
        try {
            return withTimeout(handshakeTimeout) {
                writes.withLock {
                    currentCoroutineContext().ensureActive()
                    synchronized(gate) {
                        checkUsable()
                        attempt.writeStarted = true
                    }
                    writeObserved(byteArrayOf(RealtimeCommand.SOFT_RESET.byte), CommunicationEvent.Category.REALTIME)
                    writeCompleted = true
                }
                var result: RealtimeOutcome.Success? = null
                while (result == null) {
                    sendRealtime(RealtimeCommand.STATUS_QUERY).getOrThrow()
                    withTimeoutOrNull(HANDSHAKE_POLL_INTERVAL) {
                        state.first { snapshot ->
                            isTerminal(snapshot.connection) || synchronized(gate) { resetReady(attempt) }
                        }
                    }
                    currentCoroutineContext().ensureActive()
                    result = synchronized(gate) {
                        checkUsable()
                        if (resetReady(attempt)) {
                            resetAttempt = null
                            stopRecoveryRequired = false
                            leaseRecoveryRequired = false
                            refreshSynchronization()
                            state.value.realtimeSuccess()
                        } else null
                    }
                }
                result
            }
        } catch (error: Exception) {
            val mayHaveBeenSent = attempt.writeStarted && (writeCompleted || error !is IllegalArgumentException)
            if (!transport.isConnected) terminate(error)
            else synchronized(gate) {
                if (resetAttempt === attempt) {
                    if (!mayHaveBeenSent) resetAttempt = previous
                    else attempt.abandoned = true
                    refreshSynchronization()
                }
            }
            if (attempt.writeStarted) recordRealtimeFailure("SOFT_RESET", error)
            currentCoroutineContext().ensureActive()
            if (error is CancellationException && error !is TimeoutCancellationException) throw error
            return error.realtimeFailure(mayHaveBeenSent)
        }
    }

    override suspend fun stop(reserve: (() -> Unit) -> Unit): RealtimeOutcome {
        currentCoroutineContext().ensureActive()
        val attempt = synchronized(gate) {
            val connection = state.value.connection
            if (connection != Connection.CONNECTED) return RealtimeOutcome.Unavailable("Session is $connection")
            leaseUnavailable()?.let { return RealtimeOutcome.Unavailable(it) }
            if (leaseRecoveryRequired) return RealtimeOutcome.Unavailable("Transport lease recovery requires explicit reset")
            if (stopAttempt != null || resetAttempt?.abandoned == false) {
                return RealtimeOutcome.Unavailable("Controller is already recovering")
            }
            stopUnavailable()?.let { return RealtimeOutcome.Unavailable(it) }
            StopAttempt(stopRecoveryRequired).also { accepted ->
                reserve {
                    stopAttempt = accepted
                    invalidateNormalCommands("Controller Stop invalidated the outstanding line")
                    refreshSynchronization()
                }
            }
        }
        try {
            return withTimeoutOrNull(handshakeTimeout) { stopAndObserve(attempt) } ?: synchronized(gate) {
                when {
                    attempt.confirmed && !terminal() -> stopSuccess(attempt)
                    attempt.writeStarted -> RealtimeOutcome.Unconfirmed("Timed out waiting for Stop confirmation")
                    else -> RealtimeOutcome.Unavailable("Timed out waiting for the Stop writer")
                }
            }
        } catch (failure: Exception) {
            if (!transport.isConnected) terminate(failure)
            else if (attempt.writeStarted) recordRealtimeFailure("STOP", failure)
            currentCoroutineContext().ensureActive()
            if (failure is CancellationException) throw failure
            if (failure is IllegalArgumentException && !attempt.writeCompleted) {
                synchronized(gate) { stopRecoveryRequired = attempt.previouslyUncertain }
                return failure.realtimeFailure(mayHaveBeenSent = false)
            }
            return synchronized(gate) {
                if (attempt.confirmed && !terminal()) stopSuccess(attempt)
                else failure.realtimeFailure(attempt.writeStarted)
            }
        } finally {
            synchronized(gate) {
                stopAttempt = null
                if (terminal()) return@synchronized
                if (attempt.confirmed) {
                    discardPending(CommandCorrelationException("Firmware Stop discarded the outstanding line"))
                    stopRecoveryRequired = false
                    unownedAcknowledgment = false
                    val snapshot = state.value
                    refreshSynchronization(if (snapshot.follows(attempt)) snapshot
                        else snapshot.copy(status = null, reportedAt = null, executingLineChangedAt = null))
                } else refreshSynchronization()
            }
        }
    }

    private suspend fun stopAndObserve(attempt: StopAttempt): RealtimeOutcome {
        writes.withLock {
            currentCoroutineContext().ensureActive()
            synchronized(gate) {
                checkUsable()
                if (attempt.interrupted) return RealtimeOutcome.Unavailable("Session reset before Stop could be sent")
                val reason = stopUnavailable()
                if (reason != null) return RealtimeOutcome.Unavailable(reason)
                attempt.writeStarted = true
                stopRecoveryRequired = true
            }
            writeObserved(byteArrayOf(0x19), CommunicationEvent.Category.REALTIME)
            attempt.writeCompleted = true
        }
        while (true) {
            sendRealtime(RealtimeCommand.STATUS_QUERY).getOrThrow()
            withTimeoutOrNull(HANDSHAKE_POLL_INTERVAL) {
                state.first { snapshot ->
                    synchronized(gate) {
                        attempt.interrupted || isTerminal(snapshot.connection) || snapshot.follows(attempt)
                    }
                }
            } ?: continue
            return synchronized(gate) {
                if (attempt.interrupted || isTerminal(state.value.connection)) {
                    return@synchronized RealtimeOutcome.Unconfirmed("Session changed before Stop was observed")
                }
                stopSuccess(attempt)
            }
        }
    }

    private fun stopSuccess(attempt: StopAttempt): RealtimeOutcome.Success {
        val snapshot = state.value
        return if (snapshot.follows(attempt)) snapshot.realtimeSuccess()
        else RealtimeOutcome.Success(null, snapshot.reportSequence, snapshot.commandEpoch)
    }

    private fun MachineSnapshot.follows(attempt: StopAttempt) =
        status != null && attempt.feedbackSequence?.let { reportSequence > it } == true

    private fun stopUnavailable(): String? {
        val snapshot = state.value
        val mode = snapshot.status?.state?.type
        return when {
            !grblHalIdentified -> "Firmware Stop requires identified grblHAL"
            snapshot.reportedAt?.isAfter(Instant.now().minus(STOP_STATUS_MAX_AGE.toJavaDuration())) != true -> "Firmware Stop needs a fresh controller state"
            blockingAlarmLatched || snapshot.alarmCode != null ||
                mode !in setOf(ControllerStateType.IDLE, ControllerStateType.RUN, ControllerStateType.HOLD, ControllerStateType.DOOR) ->
                "Firmware Stop is unavailable in ${snapshot.status?.executionState ?: "unknown state"}"
            else -> null
        }
    }

    private fun resetReady(attempt: ResetAttempt): Boolean {
        val sequence = attempt.bannerReportSequence ?: return false
        return resetAttempt === attempt && state.value.status != null && state.value.reportSequence > sequence
    }

    private fun invalidateForReset(attempt: ResetAttempt) {
        if (!attempt.invalidated) {
            attempt.invalidated = true
            invalidateNormalCommands("Controller reset; previous line outcome unknown")
        }
        refreshSynchronization()
    }

    private fun invalidateNormalCommands(reason: String) {
        commandEpoch++
        // A known-unsent control may leave the old line's reply outstanding.
        // Keep its abandoned slot until a reply drains it or a boundary replaces it.
        pending?.let { request ->
            request.abandoned = true
            request.response.completeExceptionally(CommandCorrelationException(reason))
        }
    }

    override suspend fun queryStatus(): ControllerStatus {
        val generation = synchronized(gate) {
            leaseUnavailable()?.let { throw IOException(it) }
            leaseGeneration
        }
        return statusQueries.withLock { queryStatus(generation) }
    }

    private suspend fun queryStatus(generation: Long): ControllerStatus {
        val sequence = synchronized(gate) {
            checkUsable()
            checkLeaseGeneration(generation)
            state.value.reportSequence
        }
        try {
            return withTimeout(commandTimeout) {
                writeRealtime(RealtimeCommand.STATUS_QUERY) { checkLeaseGeneration(generation) }.getOrThrow()
                val observed = state.first { (it.reportSequence > sequence && it.status != null) || isTerminal(it.connection) }
                synchronized(gate) {
                    checkUsable()
                    checkLeaseGeneration(generation)
                }
                checkNotNull(observed.status)
            }
        } catch (error: Throwable) {
            if (!transport.isConnected) terminate(error)
            else recordRealtimeFailure("Status query", error)
            throw error
        }
    }

    private fun recordRealtimeFailure(operation: String, error: Throwable) = synchronized(gate) {
        if (!terminal()) {
            val detail = when (error) {
                is IllegalArgumentException -> "local rejection"
                is CancellationException -> "cancelled; outcome may be unknown"
                else -> "failed; outcome may be unknown"
            }
            mutableState.value = state.value.copy(lastRealtimeFailure = "$operation $detail: ${error.message}")
        }
    }

    /** Called only after session admission, immediately at the coordinated write boundary. */
    private suspend fun writeObserved(bytes: ByteArray, category: CommunicationEvent.Category) {
        val text = if (category == CommunicationEvent.Category.COMMAND) bytes.decodeToString() else {
            val byte = bytes.single().toInt() and 0xff
            if (byte in 32..126) byte.toChar().toString() else "0x%02X".format(byte)
        }
        val attempt = traffic.publish(CommunicationEvent.Direction.TX, category, text, CommunicationEvent.Outcome.ATTEMPTED)
        try {
            transport.write(bytes)
        } catch (error: Throwable) {
            traffic.publish(
                CommunicationEvent.Direction.TX, category, text,
                if (error is IllegalArgumentException) CommunicationEvent.Outcome.LOCAL_REJECTION else CommunicationEvent.Outcome.UNCERTAIN,
                attempt, error.message ?: error.javaClass.simpleName,
            )
            throw error
        }
    }

    override suspend fun acquireTransportLease(
        acquisitionTimeout: Duration,
        duration: Duration,
        recoveryDelay: Duration,
    ): TransportLease {
        require(acquisitionTimeout.isFinite() && acquisitionTimeout.isPositive())
        require(duration.isFinite() && duration.isPositive())
        require(recoveryDelay.isFinite() && recoveryDelay.isPositive())
        synchronized(gate) {
            checkLeaseAdmission()
            if (acquiringLease || transportLease != null) throw IOException("Transport is reserved for a lease")
            acquiringLease = true
        }
        var granted: Lease? = null
        try {
            return withTimeoutOrNull(acquisitionTimeout) {
                awaitLeaseCommandBoundary()
                val baseline = sendLeaseStatusProbe {
                    checkLeaseAdmission()
                    probingLease = true
                }
                state.first { it.reportSequence > baseline || isTerminal(it.connection) }
                reads.withLock {
                    currentCoroutineContext().ensureActive()
                    synchronized(gate) {
                        checkLeaseAdmission()
                        val snapshot = state.value
                        val age = snapshot.reportedAt?.let { JavaDuration.between(it, Instant.now()) }
                        if (pending != null || !decoder.atLineBoundary ||
                            snapshot.reportSequence <= baseline || snapshot.status?.state?.type != ControllerStateType.IDLE ||
                            age == null || age.isNegative || age > ADMISSION_STATUS_MAX_AGE
                        ) throw IOException("Transport lease requires a fresh Idle report at a synchronized line boundary")
                        Lease(duration, recoveryDelay).also {
                            granted = it
                            transportLease = it
                            leaseGeneration++
                            commandEpoch++
                            invalidateLeaseObservation()
                        }
                    }
                }
            } ?: throw IOException("Timed out waiting to acquire transport lease")
        } catch (error: Throwable) {
            granted?.close()
            if (!transport.isConnected) terminate(error)
            throw error
        } finally {
            synchronized(gate) {
                probingLease = false
                acquiringLease = false
            }
        }
    }

    private fun checkLeaseAdmission() {
        checkUsable()
        if (resetAttempt != null || stopAttempt != null || state.value.resetRequired) {
            throw IOException("Controller recovery prevents transport leasing")
        }
    }

    private suspend fun awaitLeaseCommandBoundary() {
        while (true) {
            val request = synchronized(gate) {
                checkLeaseAdmission()
                pending ?: return
            }
            request.response.join()
            // Cancellation or a timeout leaves a slot until its late response drains.
            state.first { it.normalCommandsSynchronized || it.resetRequired || isTerminal(it.connection) }
        }
    }

    private suspend fun sendLeaseStatusProbe(admit: () -> Unit = {}): Long = writes.withLock {
        currentCoroutineContext().ensureActive()
        val sequence = synchronized(gate) {
            checkUsable()
            admit()
            state.value.reportSequence
        }
        writeObserved(byteArrayOf(RealtimeCommand.STATUS_QUERY.byte), CommunicationEvent.Category.STATUS)
        sequence
    }

    private fun leaseUnavailable(): String? =
        if (probingLease || transportLease != null) "Transport is reserved for a lease" else null

    private fun checkLeaseGeneration(generation: Long) {
        leaseUnavailable()?.let { throw IOException(it) }
        if (generation != leaseGeneration) throw IOException("Request invalidated by a transport lease")
    }

    private fun invalidateLeaseObservation() {
        refreshSynchronization(state.value.copy(status = null, reportedAt = null, executingLineChangedAt = null))
    }

    private inner class Lease(duration: Duration, private val recoveryDelay: Duration) : TransportLease {
        val resumeReader = CompletableDeferred<Unit>()
        var readingOrdinaryProtocol = false
            private set
        private var revoked = false
        private var inFlight = 0
        private var wrote = false
        private var deadline = TimeSource.Monotonic.markNow() + duration
        private var expiration = scheduleExpiry()

        private fun scheduleExpiry(): Job {
            val scheduledDeadline = deadline
            return scope.launch {
                while (!scheduledDeadline.hasPassedNow()) delay(-scheduledDeadline.elapsedNow())
                synchronized(gate) {
                    if (deadline == scheduledDeadline) revoke(clean = false)
                }
            }
        }

        override fun renew(duration: Duration) {
            require(duration.isFinite() && duration.isPositive())
            synchronized(gate) {
                checkActive()
                deadline = TimeSource.Monotonic.markNow() + duration
                expiration.cancel()
                expiration = scheduleExpiry()
            }
        }

        private fun checkActive() {
            checkUsable()
            if (!transport.isConnected) {
                val error = IOException("Controller disconnected")
                terminate(error)
                throw error
            }
            if (!revoked && deadline.hasPassedNow()) revoke(clean = false)
            if (revoked || transportLease !== this) throw IOException("Transport lease is revoked")
        }

        override suspend fun read(buffer: ByteArray): Int = withTransport(reads) {
            val count = transport.read(buffer)
            if (count < 0) {
                val error = IOException("Controller disconnected")
                terminate(error)
                throw error
            }
            count
        }

        override suspend fun write(bytes: ByteArray) = withTransport(writes, writing = true) {
            transport.write(bytes)
        }

        private suspend fun <T> withTransport(lock: Mutex, writing: Boolean = false, io: suspend () -> T): T {
            synchronized(gate) { checkActive() }
            return lock.withLock {
                currentCoroutineContext().ensureActive()
                synchronized(gate) {
                    checkActive()
                    inFlight++
                    if (writing) wrote = true
                }
                try {
                    val result = io()
                    synchronized(gate) { checkActive() }
                    result
                } catch (error: Throwable) {
                    if (!transport.isConnected) terminate(error)
                    throw error
                } finally {
                    synchronized(gate) { inFlight-- }
                }
            }
        }

        override fun releaseCleanly() = synchronized(gate) {
            checkActive()
            if (inFlight != 0) throw IOException("Transport lease I/O is still in flight")
            revoke(clean = true)
        }

        override fun close() = synchronized(gate) { revoke(clean = false) }

        private fun revoke(clean: Boolean) {
            if (revoked || transportLease !== this || terminal()) return
            revoked = true
            expiration.cancel()
            if (clean) {
                transportLease = null
                invalidateLeaseObservation()
                resumeReader.complete(Unit)
            } else scope.launch { recover() }
        }

        private suspend fun recover() {
            try {
                // Old I/O finishes under its existing transport deadlines. Start the
                // quiet period only once no old write can reach the wire.
                writes.withLock {}
                reads.withLock {}
                delay(recoveryDelay)
                synchronized(gate) {
                    checkUsable()
                    leaseRecoveryRequired = wrote
                    readingOrdinaryProtocol = true
                    refreshSynchronization()
                    resumeReader.complete(Unit)
                }
                val observed = withTimeoutOrNull(commandTimeout) {
                    val sequence = sendLeaseStatusProbe()
                    state.first { it.reportSequence > sequence || isTerminal(it.connection) }
                }
                synchronized(gate) {
                    if (observed?.status == null) leaseRecoveryRequired = true
                }
            } catch (error: Throwable) {
                if (!transport.isConnected) terminate(error)
                else synchronized(gate) { leaseRecoveryRequired = true }
            } finally {
                synchronized(gate) {
                    if (!terminal()) {
                        transportLease = null
                        refreshSynchronization()
                    }
                }
            }
        }
    }

    private suspend fun readLoop() {
        try {
            val buffer = ByteArray(1_024)
            while (true) {
                currentCoroutineContext().ensureActive()
                val paused = reads.withLock {
                    val lease = synchronized(gate) { transportLease?.takeUnless { it.readingOrdinaryProtocol } }
                    if (lease != null) return@withLock lease.resumeReader
                    val count = transport.read(buffer)
                    if (count < 0) throw IOException("Controller disconnected")
                    val recovering = synchronized(gate) { leaseRecoveryRequired }
                    decoder.accept(buffer, count, recovering, ::receive)
                    null
                }
                paused?.await()
            }
        } catch (error: Throwable) {
            terminate(error)
        }
    }

    private fun receive(line: String) = synchronized(gate) {
        val message = GrblProtocol.parse(line)
        val receivedAt = Instant.now()
        val category = when (message) {
            is GrblMessage.Status -> CommunicationEvent.Category.STATUS
            is GrblMessage.Ok -> CommunicationEvent.Category.ACKNOWLEDGMENT
            is GrblMessage.Error -> CommunicationEvent.Category.ERROR
            is GrblMessage.Alarm -> CommunicationEvent.Category.ALARM
            is GrblMessage.Startup -> CommunicationEvent.Category.STARTUP
            else -> CommunicationEvent.Category.INFORMATION
        }
        traffic.publish(CommunicationEvent.Direction.RX, category, line, CommunicationEvent.Outcome.RECEIVED)
        if (terminal()) return@synchronized
        when (message) {
            is GrblMessage.Status -> handleStatusMessage(message, receivedAt)
            is GrblMessage.Ok -> acknowledge(null)
            is GrblMessage.Error -> acknowledge(message.code)
            is GrblMessage.Alarm -> handleAlarmMessage(line, message)
            is GrblMessage.Startup -> handleStartupMessage(message, line)
            is GrblMessage.AlarmDescription -> handleAlarmDescriptionMessage(message, line)
            is GrblMessage.Information -> handleInformationMessage(line)
        }
    }

    private fun handleInformationMessage(line: String) {
        currentFirmwareInfo.accept(line)
        if (line == "[FIRMWARE:grblHAL]") grblHalIdentified = true
        if (line == "[MSG:Stop]") {
            stopAttempt?.takeIf { it.writeStarted && it.feedbackSequence == null }?.let {
                it.feedbackSequence = state.value.reportSequence
            }
        }
        collectInformation(line)
    }

    private fun handleAlarmDescriptionMessage(message: GrblMessage.AlarmDescription, line: String) {
        if (message.code in alarmDescriptions || alarmDescriptions.size < 512) {
            alarmDescriptions[message.code] = message.description
        }
        if (state.value.alarmCode == message.code) {
            mutableState.value = state.value.copy(alarmDescription = message.description)
        }
        collectInformation(line)
    }

    private fun handleStartupMessage(message: GrblMessage.Startup, line: String) {
        if (message.text.startsWith("GrblHAL ", ignoreCase = true)) grblHalIdentified = true
        stopAttempt?.interrupted = true
        val attempt = resetAttempt ?: if (state.value.connection == Connection.CONNECTING) null else {
            // An external reset is a new boundary, but never resumes application work.
            ResetAttempt().also { it.abandoned = true; resetAttempt = it }
        }
        if (attempt != null) {
            resetClearedAlarmCode = state.value.alarmCode ?: attempt.alarmCodeBeforeReset
            resetBoundaryEstablished = !attempt.abandoned
            invalidateForReset(attempt)
            if (attempt.writeStarted || attempt.abandoned) attempt.bannerReportSequence = state.value.reportSequence
        }
        discardPending(CommandCorrelationException("Startup banner invalidated the outstanding line"))
        blockingAlarmLatched = false
        unownedAcknowledgment = false
        mutableState.value = state.value.copy(
            lastMessage = line,
            status = null,
            reportedAt = null,
            executingLineChangedAt = null,
            alarmCode = null,
            alarmDescription = null,
        )
        refreshSynchronization()
    }

    private fun handleAlarmMessage(line: String, message: GrblMessage.Alarm) {
        val observed = state.value.copy(
            lastMessage = line,
            status = null,
            reportedAt = null,
            executingLineChangedAt = null,
            alarmCode = message.code,
            alarmDescription = alarmDescriptions[message.code],
        )
        observeAlarm(message.code)
        refreshSynchronization(observed)
    }

    private fun handleStatusMessage(message: GrblMessage.Status, receivedAt: Instant) {
        if (message.report.fields["FW"] == "grblHAL") grblHalIdentified = true
        val previous = state.value
        val wasAlarm = previous.alarmCode != null || previous.status?.isAlarm == true
        val code = if (message.report.isAlarm) message.report.alarmCode ?: previous.alarmCode else null
        val lineNumber = message.report.executingLineNumber
        val observed = previous.copy(
            status = message.report, reportedAt = receivedAt,
            executingLineChangedAt = when (lineNumber) {
                null -> null
                previous.status?.executingLineNumber -> previous.executingLineChangedAt ?: receivedAt
                else -> receivedAt
            },
            reportSequence = previous.reportSequence + 1, alarmCode = code,
            alarmDescription = code?.let { alarmDescriptions[it] },
        )
        if (message.report.blockingCriticalEvent == true && !blockingAlarmLatched) {
            blockingAlarmLatched = true
            resetBoundaryEstablished = false
            resetClearedAlarmCode = null
            commandEpoch++
            discardPending(CommandCorrelationException("Controller reports a blocking critical event; reset required"))
        } else if (message.report.isAlarm && (!wasAlarm || code != previous.alarmCode)) {
            observeAlarm(code, fromStatus = true)
        }
        if (!message.report.isAlarm) resetClearedAlarmCode = null
        refreshSynchronization(observed)
    }

    private fun observeAlarm(code: Int?, fromStatus: Boolean = false) {
        // Critical core events may discard the line entirely. Unknown numeric
        // extension alarms get the same conservative reset barrier, not a critical label.
        val retainedAfterReset = fromStatus && resetBoundaryEstablished &&
            code != null && code == resetClearedAlarmCode
        // Learning the retained post-reset code is not a new event and must not
        // interrupt an operator's already pending unlock/homing request.
        if (retainedAfterReset) return
        // Only the known pre-reset code can be retained. A new event or changed
        // code ends that history; absence of $C:1 says nothing about alarm age.
        if (code != null || !fromStatus || resetAttempt?.bannerReportSequence == null) {
            resetClearedAlarmCode = null
        }
        commandEpoch++
        if (code != null && ControllerAlarm.fromCode(code).isCritical != false) {
            blockingAlarmLatched = true
            resetBoundaryEstablished = false
        }
        if (code == null && !(fromStatus && resetAttempt?.bannerReportSequence != null)) {
            resetBoundaryEstablished = false
        }
        val error = CommandCorrelationException("Controller alarm ${code ?: "unknown"}; line outcome unknown")
        if (blockingAlarmLatched) discardPending(error)
        else pending?.let { abandon(it, error) }
        refreshSynchronization()
    }

    private fun collectInformation(line: String) {
        mutableState.value = state.value.copy(lastMessage = line)
        pending?.takeUnless { it.abandoned }?.let {
            if (it.lines.size >= 256) {
                abandon(it, CommandCorrelationException("Response line limit exceeded; acknowledgment unresolved"))
            } else it.lines.add(line)
        }
    }

    private fun discardPending(error: Throwable) {
        pending?.let {
            it.abandoned = true
            it.response.completeExceptionally(error)
        }
        pending = null
    }

    /** Derive protocol availability separately from transport health and alarm presentation. */
    private fun refreshSynchronization(snapshot: MachineSnapshot = state.value) {
        val unknownAlarm = (snapshot.alarmCode != null || snapshot.status?.isAlarm == true) &&
            snapshot.alarm?.isCritical == null && !resetBoundaryEstablished
        val reset = resetAttempt?.takeIf { it.invalidated }
        val resetRequired = leaseRecoveryRequired || (stopAttempt == null && stopRecoveryRequired) || blockingAlarmLatched || unownedAcknowledgment || unknownAlarm ||
            (reset != null && (reset.abandoned || reset.bannerReportSequence == null))
        mutableState.value = snapshot.copy(
            resetRequired = resetRequired,
            resetInProgress = reset != null && !reset.abandoned,
            normalCommandsSynchronized = !resetRequired && reset == null && stopAttempt == null &&
                transportLease == null && pending?.abandoned != true,
            commandEpoch = commandEpoch,
        )
    }

    private fun acknowledge(errorCode: Int?) {
        if (blockingAlarmLatched) return
        // A pending control owns the boundary. An abandoned line may drain
        // before it, but an unowned ACK can never complete the transition.
        if (pending?.abandoned != true &&
            (stopAttempt != null || stopRecoveryRequired || resetAttempt?.invalidated == true)
        ) return
        val request = pending ?: run {
            if (state.value.connection == Connection.CONNECTING) {
                // Firmware may emit startup-block acknowledgments or NVS diagnostics.
                // No line command has been admitted during the status-only handshake.
                mutableState.value = state.value.copy(lastMessage = errorCode?.let { "error:$it" } ?: "ok")
                return
            }
            commandEpoch++
            unownedAcknowledgment = true
            refreshSynchronization()
            return
        }
        pending = null
        refreshSynchronization()
        request.response.complete(CommandAcknowledgment(errorCode, Collections.unmodifiableList(request.lines.toList()), state.value.reportSequence))
    }

    /** Keep one tombstone for a transmitted line; only its acknowledgment can drain it. */
    private fun abandon(request: Pending, error: Throwable, knownNotSent: Boolean = false) {
        if (pending !== request || (request.abandoned && !knownNotSent)) return
        request.abandoned = true
        if (request.transmissionStarted && !knownNotSent) {
            commandEpoch++
        } else {
            pending = null
        }
        request.response.completeExceptionally(error)
        refreshSynchronization()
    }

    private fun checkNormalCommands() {
        checkUsable()
        if (acquiringLease || transportLease != null) throw IOException("Transport is reserved for a lease")
        if (!state.value.normalCommandsSynchronized) {
            throw CommandCorrelationException(
                if (state.value.resetRequired) "Explicit reset required; transport and status remain available"
                else "Normal command correlation unresolved; drain the old response or explicitly reset",
            )
        }
    }

    private fun checkUsable(allowConnecting: Boolean = false) {
        val connection = state.value.connection
        if (connection != Connection.CONNECTED && !(allowConnecting && connection == Connection.CONNECTING)) {
            throw IOException("Session is $connection", state.value.failure?.let(::IOException))
        }
    }

    private fun terminal() = isTerminal(state.value.connection)
    private fun isTerminal(connection: Connection) = connection == Connection.FAILED || connection == Connection.CLOSED

    private fun terminate(error: Throwable, connection: Connection = Connection.FAILED) {
        synchronized(gate) {
            if (terminal()) return
            try { transport.close() } catch (cleanup: Throwable) { error.addSuppressed(cleanup) }
            currentFirmwareInfo.clear()
            mutableState.value = state.value.copy(
                executingLineChangedAt = null, connection = connection, failure = error.message ?: error.javaClass.simpleName,
                normalCommandsSynchronized = false, resetInProgress = false, resetRequired = true,
            )
            resetAttempt = null
            transportLease = null
            pending?.let { request ->
                request.response.completeExceptionally(
                    if (request.transmissionStarted) IOException("Session terminated; unacknowledged line outcome unknown", error) else error,
                )
            }
            pending = null
            owner.cancel(CancellationException("Session terminated", error))
        }
    }

    override fun close() { terminate(IOException("Session closed"), Connection.CLOSED) }
    override suspend fun awaitClosed() { owner.join() }
}

