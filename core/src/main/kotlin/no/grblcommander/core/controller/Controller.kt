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

    private var session: MachineSession? = null
    private var observer: Job? = null
    private var statusPoller: Job? = null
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
    ) = connect(endpoint.postConnect, intent, resetConfirmed) { controllerSession(endpoint, scope) }

    internal suspend fun connect(
        session: MachineSession,
        actions: PostConnectActions? = null,
        intent: ConnectionIntent = ConnectionIntent.MANUAL,
        resetConfirmed: Boolean = false,
    ) = connect(actions, intent, resetConfirmed) { session }

    private suspend fun connect(
        actions: PostConnectActions?,
        intent: ConnectionIntent,
        resetConfirmed: Boolean,
        create: () -> MachineSession,
    ) {
        val reset = actions?.resetController == true && intent == ConnectionIntent.MANUAL
        check(!reset || resetConfirmed) { "Confirm controller reset for this connection attempt" }
        val queries = actions?.queries().orEmpty()
        val setup = if (reset || queries.isNotEmpty()) PostConnectOperation(reset, queries) else null
        replace(setup, create)
    }

    private suspend fun replace(setup: PostConnectOperation?, create: () -> MachineSession) = lifecycle.withLock {
        check(owner.isActive)
        disposeSession()
        val next = create()
        postConnect.value = null
        try {
            next.connect()
            synchronized(gate) {
                check(owner.isActive)
                readyAfter = -1
                session = next
                val availableSetup = setup?.takeIf { !recoveryRequired.value }
                if (availableSetup != null) admit(availableSetup, next, next.normalCommandEpoch)
                postConnect.value = availableSetup
                machine.value = next.state.value
                observer = scope.launch { observeState(next) }
                statusPoller = scope.launch { pollStatus(next) }
            }
        } catch (failure: Throwable) {
            next.close()
            withContext(NonCancellable) { next.awaitClosed() }
            throw failure
        }
    }

    private suspend fun observeState(observedSession: MachineSession) {
        observedSession.state.collect { state ->
            synchronized(gate) {
                if (this.session !== observedSession) return@collect

                machine.value = state

                if (transitioning) return@collect

                active.value?.let { operation ->
                    if (state.connection != MachineSnapshot.Connection.CONNECTED) {
                        operation.interrupt("Controller session or command correlation lost")
                    } else {
                        operation.observe(state, observedSession.normalCommandEpoch == activeEpoch)
                    }
                }
            }
        }
    }

    fun run(operation: ControllerOperation) = synchronized(gate) {
        val current = checkNotNull(session) { "No controller connected" }
        val epoch = current.normalCommandEpoch
        val snapshot = current.state.value
        check(owner.isActive && !transitioning && !recoveryRequired.value && active.value == null) { "Controller is busy or closed" }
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
            if (operation.requiresRecoveryAfterRetirement) recoveryRequired.value = true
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
        check(owner.isActive && !transitioning) { "Controller is closing or recovering" }
        return checkNotNull(session) { "No controller connected" }
    }

    suspend fun reset() = lifecycle.withLock {
        val current: MachineSession
        val operation = synchronized(gate) {
            current = checkNotNull(session)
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

    suspend fun disconnect() = lifecycle.withLock { disposeSession() }

    suspend fun close() = lifecycle.withLock {
        withContext(NonCancellable) {
            disposeSession()
            owner.cancelAndJoin()
        }
    }

    private suspend fun disposeSession() = withContext(NonCancellable) {
        val current: MachineSession
        val operation = synchronized(gate) {
            current = session ?: return@withContext
            transitioning = true
            active.value?.also { it.interrupt("Controller session closed") }
        }
        current.close()
        statusPoller?.cancelAndJoin()
        operation?.awaitFinished()
        observer?.cancelAndJoin()
        current.awaitClosed()
        synchronized(gate) {
            machine.value = current.state.value
            session = null
            activeEpoch = null
            observer = null
            statusPoller = null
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
