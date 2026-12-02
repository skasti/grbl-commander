package no.grblcommander.core.commands

import java.io.Closeable
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import no.grblcommander.machine.protocol.ControllerStateType
import no.grblcommander.machine.session.CommandAcknowledgment
import no.grblcommander.machine.session.CommandCorrelationException
import no.grblcommander.machine.session.CommandDispatchPausedException
import no.grblcommander.machine.session.MachineSession
import no.grblcommander.machine.session.MachineSnapshot

/** Single execution. Capacity excludes the one command held by the buffer worker. */
internal class CommandBuffer(
    private val session: MachineSession,
    capacity: Int = DEFAULT_CAPACITY,
    private val epoch: Long = session.normalCommandEpoch,
    private val canDispatch: (MachineSnapshot) -> Boolean = { snapshot ->
        snapshot.alarm == null && snapshot.status?.state?.type in
            setOf(ControllerStateType.RUN, ControllerStateType.IDLE)
    },
    private val continueAfterRejection: Boolean = false,
) : Closeable {
    init { require(capacity in 1 until Channel.UNLIMITED) }

    private enum class Gate { OPEN, SUSPENDED, CLOSED }
    private var snapshot = session.state.value
    private val gate = MutableStateFlow(Gate.OPEN)
    private var explicitlyHeld = false
    init { updateGate() }

    val suspended: Boolean get() = gate.value == Gate.SUSPENDED

    @Synchronized
    fun hold() {
        if (gate.value == Gate.CLOSED) {
            return
        }
        explicitlyHeld = true
        updateGate()
    }

    @Synchronized
    fun resume() {
        explicitlyHeld = false
        updateGate()
    }

    @Synchronized
    private fun observeMachineState(snapshot: MachineSnapshot) {
        if (gate.value == Gate.CLOSED) return
        this.snapshot = snapshot

        updateGate()
    }

    private fun updateGate() {
        if (gate.value == Gate.CLOSED) {
            return
        }

        gate.value = when {
            explicitlyHeld || !canDispatch(snapshot) -> Gate.SUSPENDED
            else -> Gate.OPEN
        }
    }

    private var reportHandler: ((Command, CommandResult, MachineSnapshot) -> Unit)? = null
    @Volatile private var worker: Job? = null

    @Synchronized
    internal fun bindReport(handler: (Command, CommandResult, MachineSnapshot) -> Unit) {
        check(worker == null && gate.value != Gate.CLOSED) { "Report handler must be bound before the buffer starts" }
        check(reportHandler == null) { "Report handler is already bound" }
        reportHandler = handler
    }

    private fun report(command: Command, result: CommandResult) {
        reportHandler?.invoke(command, result, session.state.value)
    }

    internal suspend fun awaitDispatchEligibility() {
        while (true) {
            // StateFlow collectors can be scheduled after an acknowledgment wakes the worker.
            // Re-read the session snapshot at each claim so a published Hold cannot be skipped.
            observeMachineState(session.state.value)
            when (gate.value) {
                Gate.OPEN -> return // For the worker, this read admits its current command.
                Gate.CLOSED -> throw CancellationException("Buffer closed")
                Gate.SUSPENDED -> gate.first { it != Gate.SUSPENDED }
            }
        }
    }

    private suspend fun dispatch(request: Request): CommandAcknowledgment {
        val command = request.command
        while (true) {
            awaitDispatchEligibility()
            currentCoroutineContext().ensureActive()
            try {
                return session.executeLine(
                    command.text, epoch,
                    onUncertainWrite = {
                        request.outcomeUnknown = true
                        report(command, CommandResult.UncertainWrite)
                    },
                    onSent = {
                        request.outcomeUnknown = true
                        report(command, CommandResult.Sent)
                    },
                    permitWrite = {
                        observeMachineState(session.state.value)
                        gate.value == Gate.OPEN
                    },
                )
            } catch (_: CommandDispatchPausedException) {
                // The line never reached the transport. Wait for dispatch to reopen.
            }
        }
    }

    private class Request(
        val command: Command,
        val result: CompletableDeferred<CommandAcknowledgment>? = null,
    ) {
        var outcomeUnknown = false
    }

    private val queue = Channel<Request>(capacity, onUndeliveredElement = {
        it.result?.completeExceptionally(CommandCorrelationException("Buffer closed before transmission"))
    })
    private val terminated = CompletableDeferred<Unit>()

    private fun createWorker(executionScope: CoroutineScope) = executionScope.launch(start = CoroutineStart.LAZY) {
        val stateObserver = launch(start = CoroutineStart.UNDISPATCHED) {
            session.state.collect { snapshot ->
                if (session.normalCommandEpoch != epoch || snapshot.connection != MachineSnapshot.Connection.CONNECTED) invalidate()
                else observeMachineState(snapshot)
            }
        }
        try {
            for (request in queue) {
                val reply = try {
                    dispatch(request)
                } catch (error: Exception) {
                    report(request.command, CommandResult.Interrupted(error))
                    request.result?.completeExceptionally(
                        if (request.outcomeUnknown) CommandOutcomeUnknownException(error) else error,
                    )
                    if (error is CancellationException) throw error
                    break
                }
                request.result?.complete(reply)
                report(request.command, CommandResult.Reply(reply))
                if (!reply.accepted && !continueAfterRejection) break
            }
        } finally {
            stateObserver.cancelAndJoin()
        }
    }.also { task ->
        task.invokeOnCompletion {
            invalidate()
            terminated.complete(Unit)
        }
    }

    @Synchronized
    fun start(executionScope: CoroutineScope) {
        checkNotNull(executionScope.coroutineContext[Job]) { "An execution lifetime is required" }
        check(gate.value != Gate.CLOSED) { "Buffer is closed" }
        check(worker == null) { "Buffer has already started or closed" }
        val task = createWorker(executionScope)
        worker = task
        check(task.start()) { "Buffer has already started or closed" }
    }
    suspend fun enqueue(command: Command) = queue.send(Request(command))

    val canSend: Boolean
        get() = worker?.isActive == true && gate.value != Gate.CLOSED &&
            session.normalCommandEpoch == epoch && session.state.value.normalCommandsSynchronized

    suspend fun execute(line: String): CommandAcknowledgment = execute(Command(CommandSource.Terminal, null, line))

    suspend fun execute(command: Command): CommandAcknowledgment {
        currentCoroutineContext().ensureActive()
        if (!canSend) throw CommandCorrelationException("Workflow command correlation is unavailable")
        val result = CompletableDeferred<CommandAcknowledgment>()
        try {
            queue.send(Request(command, result))
            return result.await()
        } catch (cancelled: CancellationException) {
            close()
            throw cancelled
        }
    }

    fun finishProduction() { queue.close() }

    /** Retire queued work while allowing a claimed physical write to settle. */
    @Synchronized
    fun invalidate() {
        gate.value = Gate.CLOSED
        queue.cancel()
    }

    @Synchronized
    override fun close() {
        invalidate()
        worker?.cancel() ?: terminated.complete(Unit)
    }

    suspend fun awaitClosed() = terminated.await()

    companion object {
        const val DEFAULT_CAPACITY = 8
    }
}
