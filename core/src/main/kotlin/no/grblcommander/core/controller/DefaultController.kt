package no.grblcommander.core.controller

import java.time.Instant
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import no.grblcommander.core.STATUS_POLL_INTERVAL
import no.grblcommander.core.commands.CommandOutcomeUnknownException
import no.grblcommander.core.connection.ControllerEndpoint
import no.grblcommander.core.connection.PostConnectActions
import no.grblcommander.core.connection.controllerSession
import no.grblcommander.core.controller.Controller.ConnectionIntent
import no.grblcommander.core.controller.Controller.SessionIdentity
import no.grblcommander.core.controller.ControllerActionException.Reason
import no.grblcommander.filesystem.Folder
import no.grblcommander.filesystem.grbl.GrblFileSystem
import no.grblcommander.filesystem.grbl.GrblStorageException
import no.grblcommander.machine.firmware.FirmwareInfo
import no.grblcommander.machine.firmware.OptionKey
import no.grblcommander.machine.protocol.ControllerStateType
import no.grblcommander.machine.protocol.GrblProtocol
import no.grblcommander.machine.session.*

/** Exclusive owner of one connection and at most one accepted execution. */
class DefaultController(
    parent: CoroutineScope,
    private val sessionFactory: (ControllerEndpoint, CoroutineScope) -> MachineSession,
    private val now: () -> Instant = Instant::now,
    private val onToolChange: ((String?, Deferred<RealtimeOutcome>) -> Unit)? = null,
) : Controller {
    constructor(
        parent: CoroutineScope,
        now: () -> Instant = Instant::now,
        onToolChange: ((String?, Deferred<RealtimeOutcome>) -> Unit)? = null,
    ) : this(parent, ::controllerSession, now, onToolChange)

    private val owner = SupervisorJob(requireNotNull(parent.coroutineContext[Job]))
    private val scope = CoroutineScope(parent.coroutineContext + owner)
    private val gate = Any()
    private val lifecycle = Mutex()
    private val machine = MutableStateFlow(MachineSnapshot())
    override val state = machine.asStateFlow()
    override val firmwareInfo: FirmwareInfo
        get() = synchronized(gate) {
            connection?.takeUnless { it.phase == ConnectionPhase.CLOSING }?.session?.firmwareInfo
                ?: FirmwareInfo.NotQueried
        }

    private val active = MutableStateFlow<Operation?>(null)
    override val activeOperation = active.asStateFlow()

    private enum class ConnectionPhase { HANDSHAKE, POST_CONNECT, READY, CLOSING }

    private class Connection(val session: MachineSession, val traffic: ControllerTrafficHistory.Source) {
        var fileSystem: Result<GrblFileSystem>? = null
        var phase = ConnectionPhase.HANDSHAKE
        var readyAfter = -1L
        lateinit var handshake: Deferred<Unit>
        lateinit var observer: Job
        var statusPoller: Job? = null
    }

    private var connection: Connection? = null
    private var nextSessionId = 0L
    private val startupEligible = AtomicBoolean(true)
    private val selected = MutableStateFlow<ControllerEndpoint?>(null)
    override val selectedEndpoint = selected.asStateFlow()
    private val identity = MutableStateFlow<SessionIdentity?>(null)
    override val sessionIdentity = identity.asStateFlow()
    private val history = ControllerTrafficHistory()
    override val traffic = history.traffic
    override val trafficCursor: Long get() = history.position
    override val droppedCommunicationEvents = history.dropped
    override fun diagnosticSnapshot() = history.snapshot()
    override fun statusIsFresh(): Boolean {
        val snapshot = state.value
        return snapshot.connection == MachineSnapshot.Connection.CONNECTED && snapshot.isFresh(now)
    }

    override suspend fun connect(
        endpoint: ControllerEndpoint,
        intent: ConnectionIntent,
        resetConfirmed: Boolean,
    ) = connect(endpoint, endpoint.postConnect, intent, resetConfirmed) { sessionFactory(endpoint, scope) }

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
        replace(endpoint, intent, createSetup = {
            if (resetConfigured || queries.isNotEmpty()) postConnectOperation(reset, queries, suppressed) else null
        }, create = create)
    }

    private suspend fun replace(
        endpoint: ControllerEndpoint,
        intent: ConnectionIntent,
        createSetup: () -> Operation?,
        create: () -> MachineSession,
    ) {
        val entry = lifecycle.withLock {
            check(owner.isActive)
            currentCoroutineContext().ensureActive()
            if (intent == ConnectionIntent.STARTUP && !startupEligible.getAndSet(false)) return
            if (intent == ConnectionIntent.MANUAL) suppressStartupConnection()
            disposeSession()
            currentCoroutineContext().ensureActive()
            synchronized(gate) {
                check(owner.isActive)
                val sessionId = SessionIdentity(++nextSessionId, endpoint)
                selected.value = endpoint
                identity.value = sessionId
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
                        entry.phase = ConnectionPhase.POST_CONNECT
                        val setup = createSetup()
                        if (setup == null) publishConnection(entry)
                        else admit(setup, entry, next.normalCommandEpoch)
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

    // Called under gate after handshake and retirement of any post-connect work.
    private fun publishConnection(entry: Connection) {
        if (connection !== entry || entry.phase != ConnectionPhase.POST_CONNECT) return
        val snapshot = entry.session.state.value
        if (snapshot.connection != MachineSnapshot.Connection.CONNECTED) return
        entry.fileSystem = try {
            Result.success(GrblFileSystem(entry.session))
        } catch (unsupported: GrblStorageException) {
            Result.failure(unsupported)
        }
        entry.phase = ConnectionPhase.READY
        machine.value = snapshot
    }

    private suspend fun observeState(entry: Connection) {
        var wasTool = false
        entry.session.state.collect { snapshot ->
            val enteredTool = synchronized(gate) {
                if (connection !== entry || entry.phase == ConnectionPhase.CLOSING) return@collect
                if (entry.phase == ConnectionPhase.HANDSHAKE) return@synchronized false
                // Continue processing session events during setup without publishing CONNECTED early.
                if (entry.phase == ConnectionPhase.READY || snapshot.connection != MachineSnapshot.Connection.CONNECTED) {
                    machine.value = snapshot
                }
                val tool = snapshot.inState(ControllerStateType.TOOL)
                val entered = tool && !wasTool
                wasTool = tool
                entered
            }
            if (enteredTool && onToolChange != null && snapshot.usable() && snapshot.isFresh(now) &&
                snapshot.status?.fields?.get("MPG") != "1" &&
                !entry.session.firmwareInfo.enabled(OptionKey.AutomaticToolChanger)
            ) {
                val ack = CompletableDeferred<RealtimeOutcome>()
                onToolChange((active.value as? GCodeOperation)?.requestedTool(), ack)
                ack.complete(entry.session.sendRealtime(RealtimeCommand.TOOL_ACK))
            }
            if (snapshot.connection == MachineSnapshot.Connection.FAILED ||
                snapshot.connection == MachineSnapshot.Connection.CLOSED
            ) scope.launch {
                entry.handshake.join()
                lifecycle.withLock {
                    if (connection === entry) disposeSession(MachineSnapshot.Connection.FAILED, snapshot.failure)
                }
            }
        }
    }

    override fun run(operation: Operation) = synchronized(gate) {
        val entry = connectedEntry()
        check(active.value == null) { "Controller is busy" }
        val epoch = entry.session.normalCommandEpoch
        check(entry.readyFor(operation::canStart)) {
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
                    if (entry.phase == ConnectionPhase.POST_CONNECT) publishConnection(entry)
                    active.value = null
                }
            }
        }
    }

    override val jogging: JogHandler = DefaultJogHandler(this, gate, now, scope)

    override val home = manualAction("\$H") { manualReady(it) && !it.inState(ControllerStateType.CHECK) }
    override val unlock = manualAction("\$X", ::manualReady)

    private fun manualAction(command: String, admission: (MachineSnapshot) -> Boolean): ControllerAction =
        DefaultControllerAction(
            available = {
                synchronized(gate) {
                    val entry = connection
                    entry != null && entry.isReady() && active.value == null && entry.readyFor(admission)
                }
            },
            request = {
                val reply = try {
                    executeLine(command, admission)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    // CommandBuffer marks an attempted or completed handoff without a correlated reply.
                    val reason = if (failure is CommandOutcomeUnknownException) Reason.UNCONFIRMED else Reason.NOT_SENT
                    throw ControllerActionException(reason, failure.message ?: "Manual command failed", failure)
                }
                if (!reply.accepted) throw ControllerActionException(Reason.REJECTED, "error:${reply.errorCode}")
            },
        )

    private fun Connection.readyFor(admission: (MachineSnapshot) -> Boolean): Boolean {
        val snapshot = session.state.value
        return snapshot.isFresh(now) && snapshot.reportSequence > readyAfter && admission(snapshot)
    }

    override suspend fun executeLine(command: String): CommandAcknowledgment = executeLine(command, ::manualReady)

    private suspend fun executeLine(
        command: String,
        admission: (MachineSnapshot) -> Boolean,
    ): CommandAcknowledgment {
        GrblProtocol.encodeCommand(command)
        currentCoroutineContext().ensureActive()
        val operation = WorkflowOperation(admission = admission) { session, epoch, _ ->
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

    /** A folder listing the mounted volumes on the caller's observed session. */
    override fun storageRoot(expectedSession: SessionIdentity): Folder? = synchronized(gate) {
        val entry = connection
        entry?.takeIf {
            identity.value == expectedSession && it.isReady()
        }?.fileSystem?.getOrNull()?.root
    }

    /** Discover mounted roots or report why storage is unavailable on this session. */
    override suspend fun discoverStorage(): List<Folder> =
        synchronized(gate) {
            checkNotNull(connectedEntry().fileSystem) { "Post-connect actions are still running" }.getOrThrow()
        }.discoverRoots()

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

    override val feedHold = realtimeAction(RealtimeCommand.FEED_HOLD)
    override val cycleStart = realtimeAction(RealtimeCommand.CYCLE_START) {
        if (it.inState(ControllerStateType.RUN)) "Cycle Start is unavailable during Run" else null
    }
    override val reset = realtimeAction(RealtimeCommand.SOFT_RESET) {
        if (it.resetInProgress) "Reset already in progress" else null
    }

    private fun realtimeAction(
        command: RealtimeCommand,
        blocked: (MachineSnapshot) -> String? = { null },
    ): ControllerAction {
        fun reason() = synchronized(gate) {
            val entry = connection
            if (entry == null || !entry.isConnected()) "Controller session is unavailable"
            else if (command == RealtimeCommand.CYCLE_START && !entry.isReady()) "Post-connect actions are still running"
            else blocked(entry.session.state.value)
        }
        return DefaultControllerAction({ reason() == null }) {
            reason()?.let { throw ControllerActionException(Reason.NOT_SENT, it) }
            ControllerActionException.from(sendRealtime(command))?.let { throw it }
        }
    }

    override suspend fun sendRealtime(command: RealtimeCommand): RealtimeOutcome = when (command) {
        RealtimeCommand.SOFT_RESET -> realtimeRequest { synchronized(gate) { connectedEntry().session }.reset() }
        RealtimeCommand.CYCLE_START -> requestCycleStart()
        RealtimeCommand.JOG_CANCEL -> realtimeRequest {
            val (operation, session) = synchronized(gate) {
                active.value to connectedEntry().session
            }
            when (operation) {
                is JogOperation -> operation.cancelAndAwait()
                null -> session.jogCancel()
                else -> RealtimeOutcome.Unavailable("Another operation owns the session")
            }
        }
        else -> realtimeRequest {
            val session = synchronized(gate) {
                connectedEntry().session.also {
                    if (command == RealtimeCommand.FEED_HOLD) active.value?.requestHold(it.state.value.reportSequence)
                }
            }
            if (command == RealtimeCommand.FEED_HOLD) session.feedHold() else session.sendRealtime(command)
        }
    }

    override suspend fun queryStatus() = synchronized(gate) { connectedEntry().session }.queryStatus()

    private suspend fun requestCycleStart(): RealtimeOutcome = realtimeRequest {
        val (session, onWritten) = synchronized(gate) {
            val session = connectedEntry().session
            val onWritten = try {
                active.value?.prepareCycleStart(session.state.value)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (rejected: IllegalStateException) {
                return@realtimeRequest RealtimeOutcome.Unavailable(
                    rejected.message ?: "The active operation rejected Cycle Start", rejected,
                )
            }
            session to onWritten
        }
        val outcome = session.cycleStart()
        if (outcome is RealtimeOutcome.Success) onWritten?.invoke(outcome.reportSequence)
        outcome
    }

    private fun Connection.isReady() = phase == ConnectionPhase.READY && isConnected()

    private fun Connection.isConnected() = owner.isActive &&
        (phase == ConnectionPhase.POST_CONNECT || phase == ConnectionPhase.READY) &&
        session.state.value.connection == MachineSnapshot.Connection.CONNECTED

    private fun connectedEntry(): Connection {
        val entry = connection ?: throw RealtimeAdmissionRejected("No controller connected")
        if (!entry.isConnected()) {
            throw RealtimeAdmissionRejected("Controller session is unavailable")
        }
        return entry
    }

    /** Stop the specified reservation, or the current manual tool change without a reservation. */
    override suspend fun stop(operation: Operation?): RealtimeOutcome = realtimeRequest {
        val selected = synchronized(gate) { connectedEntry() }
        selected.session.stop { installBarrier ->
            synchronized(gate) {
                if (connectedEntry() !== selected) throw RealtimeAdmissionRejected("Controller session changed")
                if (operation == null) {
                    if (!selected.session.state.value.inState(ControllerStateType.TOOL)) {
                        throw RealtimeAdmissionRejected("No tool change is pending")
                    }
                } else if (active.value !== operation) {
                    throw RealtimeAdmissionRejected("The operation is no longer active")
                }
                installBarrier()
            }
        }
    }

    private class RealtimeAdmissionRejected(override val message: String) : IllegalStateException(message)

    private suspend inline fun realtimeRequest(action: () -> RealtimeOutcome): RealtimeOutcome {
        currentCoroutineContext().ensureActive()
        return try {
            action()
        } catch (rejected: RealtimeAdmissionRejected) {
            RealtimeOutcome.Unavailable(rejected.message, rejected)
        }
    }

    /** Supersede automatic startup if it has yet to claim admission. */
    override fun suppressStartupConnection() {
        startupEligible.set(false)
    }

    override suspend fun disconnect() = lifecycle.withLock {
        suppressStartupConnection()
        disposeSession()
    }

    override suspend fun reconfigure(endpoint: ControllerEndpoint) = lifecycle.withLock {
        check(owner.isActive)
        suppressStartupConnection()
        disposeSession()
        synchronized(gate) {
            selected.value = endpoint
            identity.value = null
            machine.value = MachineSnapshot()
        }
    }

    override suspend fun close() = lifecycle.withLock {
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

internal fun MachineSnapshot.protocolReady() = connection == MachineSnapshot.Connection.CONNECTED &&
    normalCommandsSynchronized && !resetInProgress && !resetRequired

internal fun MachineSnapshot.usable() = protocolReady() && alarmCode == null && status?.isAlarm != true
