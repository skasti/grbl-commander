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
import no.grblcommander.machine.protocol.ControllerStateType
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
    private val realtime = Mutex()
    private val machine = MutableStateFlow(MachineSnapshot())
    val state = machine.asStateFlow()
    private val active = MutableStateFlow<ControllerOperation?>(null)
    val activeOperation = active.asStateFlow()
    private val postConnect = MutableStateFlow<PostConnectOperation?>(null)
    val latestPostConnect = postConnect.asStateFlow()

    data class SessionIdentity(val id: Long, val endpoint: ControllerEndpoint)

    private enum class ConnectionPhase { HANDSHAKE, READY, CLOSING }

    private class Connection(val session: MachineSession, val traffic: ControllerTrafficHistory.Source) {
        var phase = ConnectionPhase.HANDSHAKE
        lateinit var handshake: Deferred<Unit>
        lateinit var observer: Job
        var statusPoller: Job? = null
    }

    private var connection: Connection? = null
    private val session get() = connection?.session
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

    private var transitioning = false
    private val recoveryRequired = MutableStateFlow(false)
    val requiresRecovery = recoveryRequired.asStateFlow()
    private var readyAfter = -1L
    private var activeEpoch: Long? = null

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
        val setup = if (resetConfigured || queries.isNotEmpty()) PostConnectOperation(reset, queries, suppressed) else null
        replace(endpoint, intent, setup, create)
    }

    private suspend fun replace(
        endpoint: ControllerEndpoint,
        intent: ConnectionIntent,
        setup: PostConnectOperation?,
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
                readyAfter = -1
                machine.value = MachineSnapshot(connection = MachineSnapshot.Connection.CONNECTING)
                entry.handshake = scope.async(start = CoroutineStart.LAZY) {
                    next.connect()
                    synchronized(gate) {
                        check(owner.isActive && connection === entry && entry.phase == ConnectionPhase.HANDSHAKE)
                        check(next.state.value.connection == MachineSnapshot.Connection.CONNECTED)
                        val availableSetup = setup?.takeIf { !recoveryRequired.value || it.resetsController }
                        if (availableSetup != null) admit(availableSetup, next, next.normalCommandEpoch)
                        postConnect.value = availableSetup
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
                if (entry.phase == ConnectionPhase.READY) {
                    machine.value = snapshot
                    if (!transitioning) {
                        active.value?.let { operation ->
                            if (snapshot.connection != MachineSnapshot.Connection.CONNECTED) {
                                operation.interrupt("Controller session or command correlation lost")
                            } else {
                                operation.observe(snapshot, entry.session.normalCommandEpoch == activeEpoch)
                            }
                        }
                    }
                }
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

    fun run(operation: ControllerOperation) = synchronized(gate) {
        val current = checkNotNull(session) { "No controller connected" }
        val epoch = current.normalCommandEpoch
        val snapshot = current.state.value
        check(owner.isActive && connection?.phase == ConnectionPhase.READY &&
            !transitioning && !recoveryRequired.value && active.value == null) { "Controller is busy or closed" }
        check(snapshot.isFresh(now) && snapshot.reportSequence > readyAfter && operation.canStart(snapshot)) {
            "Controller is not ready for this operation"
        }
        admit(operation, current, epoch)
    }

    private fun admit(operation: ControllerOperation, current: MachineSession, epoch: Long) {
        operation.prepare(scope, current, epoch)
        activeEpoch = epoch
        active.value = operation
        operation.start(::handleOperationFinished)
    }

    private fun handleOperationFinished(operation: ControllerOperation) = synchronized(gate) {
        if (active.value === operation) {
            if (operation.needsFreshReportAfterRetirement) {
                readyAfter = checkNotNull(session).state.value.reportSequence
            }
            if (!transitioning) operation.recoveryAfterRetirement?.let { recoveryRequired.value = it }
            active.value = null
            activeEpoch = null
        }
    }

    suspend fun executeLine(command: String): CommandAcknowledgment {
        GrblProtocol.encodeCommand(command)
        currentCoroutineContext().ensureActive()
        val operation = CommandWorkflow { send(command) }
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
            if (observedSession.state.value.connection != MachineSnapshot.Connection.CONNECTED) return
            realtime.withLock {
                val shouldPoll = synchronized(gate) {
                    session === observedSession && !transitioning && !observedSession.state.value.resetInProgress
                }
                if (shouldPoll) {
                    try {
                        observedSession.sendRealtime(RealtimeCommand.STATUS_QUERY)
                    } catch (_: Exception) {
                        // The session records write failures. Preserve cancellation.
                        currentCoroutineContext().ensureActive()
                    }
                }
            }
        }
    }

    suspend fun sendRealtime(command: RealtimeCommand) {
        if (command == RealtimeCommand.SOFT_RESET) return reset()
        if (command == RealtimeCommand.CYCLE_START) return cycleStart(requireHold = false)
        val current = synchronized(gate) {
            val selected = realtimeSession()
            if (command == RealtimeCommand.FEED_HOLD) {
                (active.value as? Operation)?.requestHold(selected.state.value.reportSequence)
            }
            selected
        }
        realtime.withLock {
            current.sendRealtime(command) {
                synchronized(gate) {
                    check(realtimeSession() === current) { "Controller session changed" }
                    if (command == RealtimeCommand.FEED_HOLD) {
                        (active.value as? Operation)?.requestHold(current.state.value.reportSequence)
                    }
                }
            }
        }
    }

    suspend fun queryStatus() = synchronized(gate) { realtimeSession() }.queryStatus()

    suspend fun resumeFeedHold() = cycleStart(requireHold = true)

    private suspend fun cycleStart(requireHold: Boolean) {
        val current = synchronized(gate) { realtimeSession() }
        realtime.withLock {
            var resumed: Operation? = null
            var holdRequest: Long? = null
            current.sendRealtime(RealtimeCommand.CYCLE_START) {
                synchronized(gate) {
                    check(realtimeSession() === current) { "Controller session changed" }
                    val snapshot = current.state.value
                    val operation = active.value
                    val lineRun = operation as? Operation
                    val state = snapshot.status?.state
                    val fromHold = state?.type == ControllerStateType.HOLD && state.code == 0
                    val fromIdle = !requireHold && state?.type == ControllerStateType.IDLE &&
                        (operation == null || lineRun?.acceptsIdleCycleStart(snapshot.reportSequence) == true)
                    check(!recoveryRequired.value && operation !is PostConnectOperation && snapshot.usable() && snapshot.isFresh(now) &&
                        (fromHold || fromIdle)
                    ) { "Cycle Start requires eligible fresh Idle or Hold:0" }
                    resumed = lineRun
                    holdRequest = lineRun?.currentHoldRequest()
                }
            }
            synchronized(gate) {
                resumed?.takeIf { active.value === it }?.cycleStartWritten(
                    current.state.value.reportSequence, checkNotNull(holdRequest),
                )
            }
        }
    }

    private fun realtimeSession(): MachineSession {
        check(owner.isActive && connection?.phase == ConnectionPhase.READY && !transitioning) { "Controller is closing or recovering" }
        return checkNotNull(session) { "No controller connected" }
    }

    suspend fun reset() = lifecycle.withLock {
        val current: MachineSession
        val operation = synchronized(gate) {
            current = realtimeSession()
            transitioning = true
            recoveryRequired.value = true
            active.value?.also { it.interrupt("Controller reset requested") }
        }
        try {
            withContext(NonCancellable) {
                operation?.awaitFinished()
                realtime.withLock { current.reset() }
                synchronized(gate) { recoveryRequired.value = false }
            }
        } finally {
            synchronized(gate) { transitioning = false }
        }
    }

    /** Abort the exact active operation and request a coordinated firmware Stop. */
    suspend fun stop(operation: ControllerOperation): StopOutcome = lifecycle.withLock {
        val current = synchronized(gate) {
            check(active.value === operation) { "The operation is no longer active" }
            realtimeSession().also {
                transitioning = true
                recoveryRequired.value = true
                operation.interrupt("Controller Stop requested")
            }
        }
        try {
            withContext(NonCancellable) {
                operation.awaitFinished()
                realtime.withLock { current.stop() }
            }
        } finally {
            synchronized(gate) { transitioning = false }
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
            transitioning = true
            active.value?.also { it.interrupt("Controller session closed") }
        }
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
            activeEpoch = null
            transitioning = false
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
