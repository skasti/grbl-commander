package no.grblcommander.core.controller

import java.time.Duration
import java.time.Instant
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import no.grblcommander.core.STATUS_MAX_AGE
import no.grblcommander.core.STATUS_POLL_INTERVAL
import no.grblcommander.core.connection.ControllerEndpoint
import no.grblcommander.core.connection.PostConnectActions
import no.grblcommander.core.connection.controllerSession
import no.grblcommander.machine.protocol.GrblProtocol
import no.grblcommander.machine.session.*

/** Exclusive owner of one connection and at most one accepted execution. */
class Controller(
    parent: CoroutineScope,
    private val now: () -> Instant = Instant::now,
) {
    private val owner = SupervisorJob(requireNotNull(parent.coroutineContext[Job]))
    private val scope = CoroutineScope(parent.coroutineContext + owner)
    private val gate = Any()
    private val lifecycle = Mutex()
    private val machine = MutableStateFlow(MachineSnapshot())
    val state = machine.asStateFlow()
    private val active = MutableStateFlow<Operation?>(null)
    val activeOperation = active.asStateFlow()
    private val postConnect = MutableStateFlow<WorkflowOperation<List<String>>?>(null)
    val latestPostConnect = postConnect.asStateFlow()

    data class SessionIdentity(val id: Long, val endpoint: ControllerEndpoint)

    private enum class ConnectionPhase { HANDSHAKE, READY, CLOSING }

    private class Connection(val session: MachineSession, val traffic: ControllerTrafficHistory.Source) {
        var phase = ConnectionPhase.HANDSHAKE
        var readyAfter = -1L
        lateinit var handshake: Deferred<Unit>
        lateinit var observer: Job
        var statusPoller: Job? = null
    }

    private var connection: Connection? = null
    private var nextSessionId = 0L
    private var startupEligible = true
    private val selected = MutableStateFlow<ControllerEndpoint?>(null)
    val selectedEndpoint = selected.asStateFlow()
    private val identity = MutableStateFlow<SessionIdentity?>(null)
    val sessionIdentity = identity.asStateFlow()
    private val history = ControllerTrafficHistory()
    val traffic = history.traffic
    val trafficCursor: Long get() = history.position
    val droppedCommunicationEvents = history.dropped
    fun diagnosticSnapshot() = history.snapshot()
    fun statusIsFresh(): Boolean {
        val snapshot = state.value
        return snapshot.connection == MachineSnapshot.Connection.CONNECTED && snapshot.isFresh(now)
    }


    enum class ConnectionIntent { MANUAL, STARTUP }

    suspend fun connect(
        endpoint: ControllerEndpoint,
        intent: ConnectionIntent = ConnectionIntent.MANUAL,
        resetConfirmed: Boolean = false,
    ) = connect(endpoint, endpoint.postConnect, intent, resetConfirmed) { controllerSession(endpoint, scope) }

    internal suspend fun connect(
        session: MachineSession,
        actions: PostConnectActions? = null,
        intent: ConnectionIntent = ConnectionIntent.MANUAL,
        resetConfirmed: Boolean = false,
        endpoint: ControllerEndpoint = ControllerEndpoint.Tcp("localhost", 23),
    ) = connect(endpoint, actions, intent, resetConfirmed) { session }

    private suspend fun connect(
        endpoint: ControllerEndpoint,
        actions: PostConnectActions?,
        intent: ConnectionIntent,
        resetConfirmed: Boolean,
        create: () -> MachineSession,
    ) {
        val resetConfigured = actions?.resetController == true
        val reset = resetConfigured && intent == ConnectionIntent.MANUAL
        val suppressed = resetConfigured && intent == ConnectionIntent.STARTUP
        check(!reset || resetConfirmed) { "Confirm controller reset for this connection attempt" }
        val queries = actions?.queries().orEmpty()
        val setup = if (resetConfigured || queries.isNotEmpty()) postConnectOperation(reset, queries, suppressed) else null
        replace(endpoint, intent, setup, create)
    }

    private suspend fun replace(
        endpoint: ControllerEndpoint,
        intent: ConnectionIntent,
        setup: WorkflowOperation<List<String>>?,
        create: () -> MachineSession,
    ) {
        val entry = lifecycle.withLock {
            check(owner.isActive)
            if (intent == ConnectionIntent.STARTUP && !startupEligible) return
            startupEligible = false
            disposeSession()
            currentCoroutineContext().ensureActive()
            synchronized(gate) {
                check(owner.isActive)
                val sessionId = SessionIdentity(++nextSessionId, endpoint)
                selected.value = endpoint
                identity.value = sessionId
                postConnect.value = null
                val next = try {
                    create()
                } catch (failure: Exception) {
                    machine.value = MachineSnapshot(
                        connection = MachineSnapshot.Connection.FAILED, failure = failure.message,
                        normalCommandsSynchronized = false, resetRequired = true,
                    )
                    throw failure
                }
                val entry = Connection(next, history.Source(next, sessionId, scope))
                connection = entry
                machine.value = MachineSnapshot(connection = MachineSnapshot.Connection.CONNECTING)
                entry.handshake = scope.async(start = CoroutineStart.LAZY) {
                    next.connect()
                    synchronized(gate) {
                        check(owner.isActive && connection === entry && entry.phase == ConnectionPhase.HANDSHAKE)
                        check(next.state.value.connection == MachineSnapshot.Connection.CONNECTED)
                        if (setup != null) admit(setup, entry, next.normalCommandEpoch)
                        postConnect.value = setup
                        entry.phase = ConnectionPhase.READY
                        machine.value = next.state.value
                        entry.statusPoller = scope.launch { pollStatus(next) }
                    }
                }
                entry.observer = scope.launch { observeState(entry) }
                entry.handshake.start()
                entry
            }
        }
        try {
            entry.handshake.await()
        } catch (failure: Throwable) {
            val cancelled = !currentCoroutineContext().isActive
            withContext(NonCancellable) {
                lifecycle.withLock {
                    if (connection === entry) {
                        val finalState = if (cancelled) MachineSnapshot.Connection.DISCONNECTED
                            else MachineSnapshot.Connection.FAILED
                        disposeSession(finalState, if (cancelled) null else failure.message)
                    }
                }
            }
            throw failure
        }
    }

    private suspend fun observeState(entry: Connection) {
        entry.session.state.collect { snapshot ->
            val lost = synchronized(gate) {
                if (connection !== entry || entry.phase == ConnectionPhase.CLOSING) return@collect
                if (entry.phase == ConnectionPhase.READY) machine.value = snapshot
                snapshot.connection == MachineSnapshot.Connection.FAILED ||
                    snapshot.connection == MachineSnapshot.Connection.CLOSED
            }
            if (lost) scope.launch {
                entry.handshake.join()
                lifecycle.withLock {
                    if (connection === entry) disposeSession(MachineSnapshot.Connection.FAILED, snapshot.failure)
                }
            }
        }
    }

    fun run(operation: Operation) = synchronized(gate) {
        val entry = readyConnection()
        check(active.value == null) { "Controller is busy" }
        val epoch = entry.session.normalCommandEpoch
        val snapshot = entry.session.state.value
        check(snapshot.isFresh(now) && snapshot.reportSequence > entry.readyAfter && operation.canStart(snapshot)) {
            "Controller is not ready for this operation"
        }
        admit(operation, entry, epoch)
    }

    private fun admit(operation: Operation, entry: Connection, epoch: Long) {
        operation.prepare(scope, entry.session, epoch)
        active.value = operation
        operation.start {
            synchronized(gate) {
                if (active.value === operation) {
                    if (operation.needsFreshReportAfterRetirement) entry.readyAfter = entry.session.state.value.reportSequence
                    active.value = null
                }
            }
        }
    }

    suspend fun executeLine(command: String): CommandAcknowledgment {
        GrblProtocol.encodeCommand(command)
        currentCoroutineContext().ensureActive()
        val operation = WorkflowOperation { session, epoch, _ ->
            withCommands(session, epoch) { execute(command) }
        }
        run(operation)
        try {
            return operation.awaitResult()
        } catch (cancelled: CancellationException) {
            if (!currentCoroutineContext().isActive) {
                operation.interrupt("Manual command caller cancelled")
                withContext(NonCancellable) { operation.awaitFinished() }
            }
            throw cancelled
        }
    }

    private suspend fun pollStatus(observedSession: MachineSession) {
        while (currentCoroutineContext().isActive) {
            delay(STATUS_POLL_INTERVAL)
            val snapshot = observedSession.state.value
            if (snapshot.connection != MachineSnapshot.Connection.CONNECTED) return
            if (snapshot.resetInProgress) continue
            try {
                observedSession.sendRealtime(RealtimeCommand.STATUS_QUERY)
            } catch (_: Exception) {
                // The session records write failures. Preserve cancellation.
                currentCoroutineContext().ensureActive()
            }
        }
    }

    suspend fun sendRealtime(command: RealtimeCommand) {
        if (command == RealtimeCommand.SOFT_RESET) return reset()
        if (command == RealtimeCommand.CYCLE_START) return cycleStart(requireHold = false)
        val current = synchronized(gate) {
            readyConnection().session.also {
                if (command == RealtimeCommand.FEED_HOLD) active.value?.requestHold(it.state.value.reportSequence)
            }
        }
        current.sendRealtime(command) {
            synchronized(gate) {
                check(readyConnection().session === current) { "Controller session changed" }
                if (command == RealtimeCommand.FEED_HOLD) active.value?.requestHold(current.state.value.reportSequence)
            }
        }
    }

    suspend fun queryStatus() = synchronized(gate) { readyConnection().session }.queryStatus()

    suspend fun resumeFeedHold() = cycleStart(requireHold = true)

    private suspend fun cycleStart(requireHold: Boolean) {
        val current = synchronized(gate) { readyConnection().session }
        var written: ((Long) -> Unit)? = null
        current.cycleStart(requireHold, isFresh = { it.isFresh(now) },
            checkApplication = { snapshot ->
                synchronized(gate) {
                    check(readyConnection().session === current) { "Controller session changed" }
                    written = active.value?.prepareCycleStart(snapshot)
                }
            },
            onWritten = { written?.invoke(it) },
        )
    }

    private fun readyConnection(): Connection {
        val entry = checkNotNull(connection) { "No controller connected" }
        check(owner.isActive && entry.phase == ConnectionPhase.READY &&
            entry.session.state.value.connection == MachineSnapshot.Connection.CONNECTED) {
            "Controller session is unavailable"
        }
        return entry
    }

    suspend fun reset() = synchronized(gate) { readyConnection().session }.reset()

    /** Issue a coordinated firmware Stop for the exact active reservation. */
    suspend fun stop(operation: Operation): StopOutcome {
        val selected = synchronized(gate) {
            check(active.value === operation) { "The operation is no longer active" }
            readyConnection()
        }
        return selected.session.stop { installBarrier ->
            synchronized(gate) {
                check(active.value === operation && readyConnection() === selected) {
                    "The operation is no longer active"
                }
                installBarrier()
            }
        }
    }

    suspend fun disconnect() = lifecycle.withLock {
        startupEligible = false
        disposeSession()
    }

    suspend fun reconfigure(endpoint: ControllerEndpoint) = lifecycle.withLock {
        check(owner.isActive)
        startupEligible = false
        disposeSession()
        synchronized(gate) {
            selected.value = endpoint
            identity.value = null
            postConnect.value = null
            machine.value = MachineSnapshot()
        }
    }

    suspend fun close() = lifecycle.withLock {
        withContext(NonCancellable) {
            disposeSession(MachineSnapshot.Connection.CLOSED)
            owner.cancelAndJoin()
            synchronized(gate) {
                machine.value = machine.value.copy(connection = MachineSnapshot.Connection.CLOSED, failure = null)
            }
        }
    }

    private suspend fun disposeSession(
        finalState: MachineSnapshot.Connection = MachineSnapshot.Connection.DISCONNECTED,
        failure: String? = null,
    ) = withContext(NonCancellable) {
        val current: Connection
        val operation = synchronized(gate) {
            current = connection ?: return@withContext
            current.phase = ConnectionPhase.CLOSING
            active.value
        }
        operation?.interrupt("Controller session closed")
        current.session.close()
        current.handshake.cancelAndJoin()
        current.statusPoller?.cancelAndJoin()
        operation?.awaitFinished()
        current.observer.cancelAndJoin()
        current.session.awaitClosed()
        current.traffic.retire()
        synchronized(gate) {
            machine.value = current.session.state.value.copy(connection = finalState, failure = failure)
            connection = null
        }
    }

}

internal fun MachineSnapshot.isFresh(now: () -> Instant): Boolean {
    val age = Duration.between(reportedAt ?: return false, now())
    return !age.isNegative && age <= STATUS_MAX_AGE
}

internal fun MachineSnapshot.protocolReady() = connection == MachineSnapshot.Connection.CONNECTED &&
    normalCommandsSynchronized && !resetInProgress && !resetRequired

internal fun MachineSnapshot.usable() = protocolReady() && alarmCode == null && status?.isAlarm != true
