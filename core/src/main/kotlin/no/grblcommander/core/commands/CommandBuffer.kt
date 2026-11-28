package no.grblcommander.core.commands

import java.io.Closeable
import java.time.Duration
import java.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import no.grblcommander.machine.session.MachineSession
import no.grblcommander.machine.session.MachineSnapshot

/** Single execution. Capacity excludes the one command held by the buffer worker. */
internal class CommandBuffer(
    private val session: MachineSession,
    capacity: Int = DEFAULT_CAPACITY,
    private val epoch: Long = session.normalCommandEpoch,
    private val now: () -> Instant = Instant::now,
) : Closeable {
    init { require(capacity in 1 until Channel.UNLIMITED) }

    private enum class Gate { OPEN, SUSPENDED, CLOSED }
    private val initialSnapshot = session.state.value
    private val gate = MutableStateFlow(
        if (initialSnapshot.status?.executionState?.substringBefore(':') == "Hold") Gate.SUSPENDED else Gate.OPEN,
    )
    private var explicitlySuspended = false
    private val initialHoldSequence = initialSnapshot.lastHoldSequence
    private var holdSequence: Long? = initialSnapshot.takeIf {
        it.status?.executionState?.substringBefore(':') == "Hold"
    }?.lastHoldSequence

    val suspended: Boolean get() = gate.value == Gate.SUSPENDED

    @Synchronized
    fun `suspend`() {
        if (gate.value != Gate.CLOSED) {
            explicitlySuspended = true
            updateGate()
        }
    }

    @Synchronized
    fun resume() {
        explicitlySuspended = false
        updateGate()
    }

    @Synchronized
    private fun observeMachineState(snapshot: MachineSnapshot) {
        if (gate.value == Gate.CLOSED) return
        val mode = snapshot.status?.executionState?.substringBefore(':')
        if (mode == "Hold" || snapshot.lastHoldSequence > initialHoldSequence) {
            holdSequence = maxOf(holdSequence ?: Long.MIN_VALUE, snapshot.lastHoldSequence)
        }
        if (mode == "Run" || mode == "Idle") {
            val heldAt = holdSequence
            if (heldAt != null && snapshot.reportSequence > heldAt && snapshot.canResumeDispatch(now)) {
                holdSequence = null
            }
        }
        updateGate()
    }

    private fun updateGate() {
        if (gate.value != Gate.CLOSED) {
            gate.value = if (explicitlySuspended || holdSequence != null) Gate.SUSPENDED else Gate.OPEN
        }
    }

    private var reportHandler: ((Command, CommandResult, MachineSnapshot) -> Unit)? = null
    private var worker: Job? = null

    @Synchronized
    internal fun bindReport(handler: (Command, CommandResult, MachineSnapshot) -> Unit) {
        check(worker == null && gate.value != Gate.CLOSED) { "Report handler must be bound before the buffer starts" }
        check(reportHandler == null) { "Report handler is already bound" }
        reportHandler = handler
    }

    private fun report(command: Command, result: CommandResult) {
        val handler = checkNotNull(reportHandler) { "Report handler must be bound before the buffer starts" }
        handler(command, result, session.state.value)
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

    private val queue = Channel<Command>(capacity)
    private val terminated = CompletableDeferred<Unit>()
    private fun createWorker(executionScope: CoroutineScope) = executionScope.launch(start = CoroutineStart.LAZY) {
        val stateObserver = launch(start = CoroutineStart.UNDISPATCHED) {
            session.state.collect(::observeMachineState)
        }
        try {
            for (command in queue) {
                val reply = try {
                    awaitDispatchEligibility()
                    currentCoroutineContext().ensureActive()
                    session.executeLine(command.text, epoch,
                        onUncertainWrite = { report(command, CommandResult.UncertainWrite) },
                        onSent = { report(command, CommandResult.Sent) },
                    )
                } catch (error: Exception) {
                    report(command, CommandResult.Interrupted(error))
                    if (error is CancellationException) throw error
                    break
                }
                report(command, CommandResult.Reply(reply))
                if (!reply.accepted) break
            }
        } finally {
            stateObserver.cancelAndJoin()
        }
    }.also { task ->
        task.invokeOnCompletion {
            synchronized(this) {
                gate.value = Gate.CLOSED
                queue.cancel()
                terminated.complete(Unit)
            }
        }
    }

    @Synchronized
    fun start(executionScope: CoroutineScope) {
        checkNotNull(executionScope.coroutineContext[Job]) { "An execution lifetime is required" }
        check(gate.value != Gate.CLOSED) { "Buffer is closed" }
        check(worker == null) { "Buffer has already started or closed" }
        checkNotNull(reportHandler) { "Report handler must be bound before the buffer starts" }
        val task = createWorker(executionScope)
        worker = task
        check(task.start()) { "Buffer has already started or closed" }
    }
    suspend fun enqueue(command: Command) = queue.send(command)
    fun finishProduction() { queue.close() }

    @Synchronized
    override fun close() {
        gate.value = Gate.CLOSED
        worker?.cancel() ?: terminated.complete(Unit)
        queue.cancel()
    }

    suspend fun awaitClosed() = terminated.await()

    companion object {
        const val DEFAULT_CAPACITY = 8
    }
}

private fun MachineSnapshot.canResumeDispatch(now: () -> Instant) =
    connection == MachineSnapshot.Connection.CONNECTED && reportedAt?.let {
        val age = Duration.between(it, now())
        !age.isNegative && age <= Duration.ofSeconds(3)
    } == true &&
        normalCommandsSynchronized && !resetInProgress && !resetRequired &&
        alarmCode == null && status?.isAlarm != true
