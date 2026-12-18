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
import no.grblcommander.machine.transport.ExclusiveTransportLease
import no.grblcommander.machine.transport.MachineTransport
import no.grblcommander.machine.transport.TransportLease
import java.io.IOException
import java.time.Instant
import java.util.*
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private val HANDSHAKE_POLL_INTERVAL = 150.milliseconds
private val JOG_CANCEL_OBSERVATION_TIMEOUT = 500.milliseconds
private val JOG_CANCEL_WRITE_TIMEOUT = 1.seconds
private const val JOG_CANCEL_BYTE = 0x85

/** One transport, one reader, one normal command in flight, no automatic replay. */
class GrblMachineSession(
    private val transport: MachineTransport,
    parentScope: CoroutineScope,
    private val handshakeTimeout: Duration = 5.seconds,
    private val statusQueryTimeout: Duration = 5.seconds,
    communicationBufferCapacity: Int = 256,
) : MachineSession {
    init {
        require(handshakeTimeout.isFinite() && handshakeTimeout.isPositive())
        require(statusQueryTimeout.isFinite() && statusQueryTimeout.isPositive())
    }

    private class Pending(val jog: Boolean) {
        val response = CompletableDeferred<CommandAcknowledgment>()
        val lines = mutableListOf<String>()
        var transmissionStarted = false
        var abandoned = false
    }

    private class JogCancelAttempt(val epoch: Long) {
        var writeStarted = false
        var observationAfter: Long? = null
        var success: RealtimeOutcome.Success? = null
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
    private var transportLease: ExclusiveTransportLease? = null
    private var pending: Pending? = null
    private var ownedJog = false
    private var waitingJogs = 0
    private var jogGeneration = 0L
    private var jogCancelAttempt: JogCancelAttempt? = null
    private var lastLineRejected = false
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
            // grblHAL processes blank lines and $ commands even with a latched parser error.
            val first = command.firstOrNull { it != ' ' }
            if (first != null && first != '$' && synchronized(gate) { lastLineRejected }) {
                val clear = exchangeLine(GrblProtocol.encodeCommand(""), epoch)
                if (!clear.accepted) throw IOException("Cannot clear previous error (error:${clear.errorCode}); command not sent")
            }
            exchangeLine(bytes, epoch, onUncertainWrite, onSent)
        }
    }

    override suspend fun jog(request: JogRequest, expectedEpoch: Long): CommandAcknowledgment {
        val generation = synchronized(gate) {
            checkNormalCommands()
            waitingJogs++
            jogGeneration
        }
        try {
            return normalCommands.withLock {
                exchangeLine(GrblProtocol.encodeCommand(request.command()), expectedEpoch, jog = true, admit = {
                    if (generation != jogGeneration) {
                        throw CommandCorrelationException("Jog invalidated before transmission")
                    }
                    val snapshot = state.value
                    check(grblHalIdentified && request.axis.name in currentFirmwareInfo.snapshot().axes) {
                        "Jog requires identified grblHAL and a confirmed axis"
                    }
                    check(snapshot.isFresh() && snapshot.alarmCode == null &&
                        (snapshot.inState(ControllerStateType.IDLE) ||
                            (ownedJog && snapshot.inState(ControllerStateType.JOG)))) {
                        "Jog requires fresh Idle or session-owned Jog without an alarm"
                    }
                })
            }
        } finally {
            synchronized(gate) { waitingJogs-- }
        }
    }

    private suspend fun exchangeLine(
        bytes: ByteArray,
        epoch: Long,
        onUncertainWrite: () -> Unit = {},
        onSent: () -> Unit = {},
        jog: Boolean = false,
        admit: () -> Unit = {},
    ): CommandAcknowledgment {
        val request = Pending(jog)
        var locallyRejected = false
        try {
            writes.withLock {
                currentCoroutineContext().ensureActive()
                val previousJogOwnership = synchronized(gate) {
                    checkNormalCommands()
                    if (epoch != commandEpoch) {
                        throw CommandCorrelationException("Line invalidated before transmission")
                    }
                    admit()
                    pending = request
                    request.transmissionStarted = true
                    ownedJog.also { ownedJog = jog }
                }
                try {
                    writeObserved(bytes, CommunicationEvent.Category.COMMAND)
                } catch (error: Throwable) {
                    locallyRejected = error is IllegalArgumentException
                    if (locallyRejected) synchronized(gate) {
                        if (pending === request) ownedJog = previousJogOwnership
                    } else onUncertainWrite()
                    throw error
                }
                onSent()
            }
            return request.response.await()
        } catch (error: Throwable) {
            if (!transport.isConnected) terminate(error)
            else synchronized(gate) { abandon(request, error, knownNotSent = locallyRejected) }
            throw error
        }
    }

    override suspend fun jogCancel(expectedEpoch: Long): RealtimeOutcome {
        currentCoroutineContext().ensureActive()
        val attempt = synchronized(gate) {
            unavailableReason()?.let { return RealtimeOutcome.Unavailable(it) }
            if (expectedEpoch != commandEpoch || resetAttempt != null || stopAttempt != null ||
                jogCancelAttempt != null || state.value.resetRequired) {
                return RealtimeOutcome.Unavailable("Jog cancellation requires the current session boundary")
            }
            if (!ownedJog || pending?.jog == false) {
                if (waitingJogs == 0) return RealtimeOutcome.Unavailable("No session-owned jog to cancel")
                // No jog bytes reached the writer. Invalidate only queued jogs,
                // without touching an unrelated pending line or sending a control byte.
                jogGeneration++
                return state.value.realtimeSuccess()
            }
            if (!jogCancelEligible()) return RealtimeOutcome.Unavailable("Controller status does not permit Jog Cancel")

            // Fence the old epoch before waiting for the writer. Do not wait for
            // normalCommands: its owner may be waiting for the reply we are cancelling.
            invalidateNormalCommands("Jog Cancel invalidated the outstanding jog line")
            JogCancelAttempt(commandEpoch).also {
                jogCancelAttempt = it
                refreshSynchronization()
            }
        }
        try {
            val written = withTimeout(JOG_CANCEL_WRITE_TIMEOUT) {
                writes.withLock {
                    currentCoroutineContext().ensureActive()
                    synchronized(gate) {
                        checkUsable()
                        if (jogCancelAttempt !== attempt || attempt.epoch != commandEpoch ||
                            !ownedJog || !jogCancelEligible()) {
                            return@withLock false
                        }
                        attempt.writeStarted = true
                    }
                    writeObserved(byteArrayOf(JOG_CANCEL_BYTE.toByte()), CommunicationEvent.Category.REALTIME)
                    synchronized(gate) { attempt.observationAfter = state.value.reportSequence }
                    true
                }
            }
            if (!written) return RealtimeOutcome.Unavailable("Jog session changed before cancellation")
            return withTimeoutOrNull(JOG_CANCEL_OBSERVATION_TIMEOUT) {
                var outcome: RealtimeOutcome? = null
                while (outcome == null) {
                    sendRealtime(RealtimeCommand.STATUS_QUERY).getOrThrow()
                    withTimeoutOrNull(HANDSHAKE_POLL_INTERVAL) {
                        state.first {
                            synchronized(gate) {
                                attempt.success != null || attempt.epoch != commandEpoch || terminal()
                            }
                        }
                    }
                    outcome = synchronized(gate) {
                        attempt.success ?: if (attempt.epoch != commandEpoch || terminal()) {
                            RealtimeOutcome.Unconfirmed("Session changed during Jog Cancel")
                        } else null
                    }
                }
                outcome
            } ?: synchronized(gate) {
                attempt.success ?: RealtimeOutcome.Unconfirmed("Jog Cancel is waiting for fresh Idle and an aligned reply stream")
            }
        } catch (error: Exception) {
            val knownNotSent = !attempt.writeStarted ||
                (attempt.observationAfter == null && error is IllegalArgumentException)
            if (!transport.isConnected) terminate(error)
            else if (knownNotSent) synchronized(gate) {
                if (jogCancelAttempt === attempt) {
                    jogCancelAttempt = null
                    refreshSynchronization()
                }
            }
            currentCoroutineContext().ensureActive()
            if (error is CancellationException && error !is TimeoutCancellationException) throw error
            return error.realtimeFailure(!knownNotSent)
        } finally {
            synchronized(gate) {
                if (!attempt.writeStarted && jogCancelAttempt === attempt && !terminal()) {
                    jogCancelAttempt = null
                    refreshSynchronization()
                }
            }
        }
    }

    private fun jogCancelEligible() = state.value.run {
        alarmCode == null && inState(ControllerStateType.JOG, ControllerStateType.IDLE)
    }

    override suspend fun sendRealtime(command: RealtimeCommand): RealtimeOutcome = when (command) {
        RealtimeCommand.SOFT_RESET -> reset()
        RealtimeCommand.FEED_HOLD -> feedHold()
        RealtimeCommand.CYCLE_START -> cycleStart()
        RealtimeCommand.TOOL_ACK, RealtimeCommand.STATUS_QUERY, RealtimeCommand.STATUS_QUERY_ALL -> writeRealtime(command)
    }

    override suspend fun feedHold(): RealtimeOutcome = writeRealtime(RealtimeCommand.FEED_HOLD)

    override suspend fun cycleStart(): RealtimeOutcome =
        writeRealtime(RealtimeCommand.CYCLE_START) { snapshot ->
            val controllerState = snapshot.status?.state
            val holdComplete = controllerState?.type == ControllerStateType.HOLD && controllerState.code == 0
            val ready = snapshot.inState(ControllerStateType.IDLE, ControllerStateType.TOOL)
            check(snapshot.normalCommandsSynchronized && !snapshot.resetInProgress && !snapshot.resetRequired &&
                snapshot.alarmCode == null && snapshot.isFresh() && (holdComplete || ready)) {
                "Cycle Start requires eligible fresh Idle, Hold:0 or Tool"
            }
        }

    private suspend fun writeRealtime(
        command: RealtimeCommand,
        checkProtocol: (MachineSnapshot) -> Unit = {},
    ): RealtimeOutcome {
        currentCoroutineContext().ensureActive()
        var attempted = false
        try {
            return writes.withLock {
                currentCoroutineContext().ensureActive()
                synchronized(gate) {
                    checkUsable()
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
            unavailableReason()?.let { return RealtimeOutcome.Unavailable(it) }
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
            unavailableReason()?.let { return RealtimeOutcome.Unavailable(it) }
            if (stopAttempt != null || jogCancelAttempt != null || resetAttempt?.abandoned == false) {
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
                        else snapshot.withoutObservations())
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
        return when {
            !grblHalIdentified -> "Firmware Stop requires identified grblHAL"
            !snapshot.isFresh() -> "Firmware Stop needs a fresh controller state"
            blockingAlarmLatched || snapshot.alarmCode != null ||
                !snapshot.inState(ControllerStateType.IDLE, ControllerStateType.RUN, ControllerStateType.HOLD, ControllerStateType.DOOR, ControllerStateType.TOOL) ->
                "Firmware Stop is unavailable in ${snapshot.status?.executionState ?: "unknown state"}"
            else -> null
        }
    }

    private fun resetReady(attempt: ResetAttempt): Boolean {
        val sequence = attempt.bannerReportSequence ?: return false
        return resetAttempt === attempt && state.value.status != null && state.value.reportSequence > sequence
    }

    private fun MachineSnapshot.withoutObservations() = copy(
        status = null,
        parserState = GCodeParserState(),
        reportedAt = null,
        executingLineChangedAt = null,
    )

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
        return statusQueries.withLock {
            val sequence = synchronized(gate) {
                checkUsable()
                state.value.reportSequence
            }
            try {
                withTimeout(statusQueryTimeout) {
                    writeRealtime(RealtimeCommand.STATUS_QUERY).getOrThrow()
                    val observed = state.first { (it.reportSequence > sequence && it.status != null) || isTerminal(it.connection) }
                    synchronized(gate) {
                        checkUsable()
                    }
                    checkNotNull(observed.status)
                }
            } catch (error: Throwable) {
                if (!transport.isConnected) terminate(error)
                else recordRealtimeFailure("Status query", error)
                throw error
            }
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
        cleanup: (suspend (TransportLease) -> Unit)?,
    ): TransportLease {
        require(acquisitionTimeout.isFinite() && acquisitionTimeout.isPositive())
        var granted: TransportLease? = null
        try {
            return withTimeoutOrNull(acquisitionTimeout) {
                normalCommands.withLock {
                    writes.withLock {
                        reads.withLock {
                            currentCoroutineContext().ensureActive()
                            synchronized(gate) {
                                checkTransportLeasable()
                                grantTransportLease(cleanup).also { granted = it }
                            }
                        }
                    }
                }
            } ?: throw IOException("Timed out waiting to acquire transport lease")
        } catch (error: Throwable) {
            // The deadline or caller can cancel before the granted lease is returned.
            granted?.close()
            throw error
        }
    }

    private fun checkTransportLeasable() {
        checkUsable()
        if (!transport.isConnected) throw IOException("Controller disconnected")

        state.value.let {
            if (!it.normalCommandsSynchronized || pending != null) {
                throw IOException("Transport lease requires synchronized command responses")
            }
            if (!decoder.atLineBoundary || !it.inState(ControllerStateType.IDLE) || !it.isFresh()
            ) {
                throw IOException("Transport lease requires a fresh Idle report and a decoder line boundary")
            }
        }

    }

    /** Called with the protocol reader, writer and gate held. */
    private fun grantTransportLease(cleanup: (suspend (TransportLease) -> Unit)?): TransportLease =
        ExclusiveTransportLease(
            transport, scope, gate, reads, writes, cleanup,
            onRelease = {
                transportLease = null
                refreshSynchronization()
            },
        ).also {
            transportLease = it
            commandEpoch++
            refreshSynchronization(state.value.withoutObservations())
        }

    private suspend fun readLoop() {
        try {
            val buffer = ByteArray(1_024)
            while (true) {
                currentCoroutineContext().ensureActive()
                val lease = reads.withLock {
                    val activeLease = synchronized(gate) { transportLease }
                    if (activeLease != null) return@withLock activeLease
                    val count = transport.read(buffer)
                    if (count < 0) throw IOException("Controller disconnected")
                    decoder.accept(buffer, count, ::receive)
                    null
                }
                lease?.awaitReleased()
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
        GCodeParserState.parse(line)?.let { report ->
            val previous = state.value
            val merged = previous.parserState.merge(report)
            if (merged != previous.parserState) {
                mutableState.value = previous.copy(
                    parserState = merged,
                    status = if (merged.activeWorkCoordinateSystem != previous.parserState.activeWorkCoordinateSystem) {
                        previous.status?.withoutWorkCoordinateOffset()
                    } else previous.status,
                )
            }
        }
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
        ownedJog = false
        jogCancelAttempt = null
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
        lastLineRejected = false
        unownedAcknowledgment = false
        mutableState.value = state.value.withoutObservations().copy(
            lastMessage = line,
            alarmCode = null,
            alarmDescription = null,
        )
        refreshSynchronization()
    }

    private fun handleAlarmMessage(line: String, message: GrblMessage.Alarm) {
        val observed = state.value.withoutObservations().copy(
            lastMessage = line,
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
        val reportedWcs = message.report.fields["WCS"]
        val parser = reportedWcs?.let {
            previous.parserState.copy(activeWorkCoordinateSystem = WorkCoordinateSystem.fromCode(it))
        } ?: previous.parserState
        val wcsChanged = reportedWcs != null && (parser.activeWorkCoordinateSystem == null ||
            parser.activeWorkCoordinateSystem != previous.parserState.activeWorkCoordinateSystem)
        val observed = previous.copy(
            status = message.report.resolveCoordinates(previous.status, wcsChanged),
            parserState = parser,
            reportedAt = receivedAt,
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
        pending?.takeUnless { it.abandoned }?.lines?.add(line)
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
        val resetRequired = (stopAttempt == null && stopRecoveryRequired) || blockingAlarmLatched || unownedAcknowledgment || unknownAlarm ||
            (reset != null && (reset.abandoned || reset.bannerReportSequence == null))
        val cancelled = jogCancelAttempt?.takeIf { attempt ->
            attempt.epoch == commandEpoch && attempt.observationAfter?.let { snapshot.reportSequence > it } == true &&
                snapshot.isFresh() && snapshot.inState(ControllerStateType.IDLE) && pending == null &&
                !resetRequired && reset == null && !terminal()
        }
        if (cancelled != null) {
            jogCancelAttempt = null
            ownedJog = false
        }
        val published = snapshot.copy(
            resetRequired = resetRequired,
            resetInProgress = reset != null && !reset.abandoned,
            normalCommandsSynchronized = !resetRequired && reset == null && stopAttempt == null &&
                jogCancelAttempt == null && transportLease == null && pending?.abandoned != true,
            commandEpoch = commandEpoch,
        )
        cancelled?.success = published.realtimeSuccess()
        mutableState.value = published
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
        if (request.jog && request.abandoned) {
            jogCancelAttempt?.takeIf { it.observationAfter != null }?.observationAfter = state.value.reportSequence
        }
        lastLineRejected = errorCode != null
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
        if (!state.value.normalCommandsSynchronized) {
            throw CommandCorrelationException(
                if (state.value.resetRequired) "Explicit reset required; transport and status remain available"
                else "Normal command correlation unresolved; drain the old response or explicitly reset",
            )
        }
    }

    /** Called with [gate] held before admitting an ordinary session operation. */
    private fun unavailableReason(allowConnecting: Boolean = false): String? {
        val connection = state.value.connection
        return when {
            connection != Connection.CONNECTED && !(allowConnecting && connection == Connection.CONNECTING) ->
                "Session is $connection"
            transportLease != null -> "Transport is reserved for a lease"
            else -> null
        }
    }

    private fun checkUsable(allowConnecting: Boolean = false) {
        unavailableReason(allowConnecting)?.let { reason ->
            throw IOException(reason, state.value.failure?.let(::IOException))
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
                parserState = GCodeParserState(),
                executingLineChangedAt = null, connection = connection, failure = error.message ?: error.javaClass.simpleName,
                normalCommandsSynchronized = false, resetInProgress = false, resetRequired = true,
            )
            resetAttempt = null
            transportLease?.invalidate()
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

