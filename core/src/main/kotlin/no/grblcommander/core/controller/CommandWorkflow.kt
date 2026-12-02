package no.grblcommander.core.controller

import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import no.grblcommander.core.commands.Command
import no.grblcommander.core.commands.CommandBuffer
import no.grblcommander.core.commands.CommandResult
import no.grblcommander.core.commands.CommandSource
import no.grblcommander.machine.protocol.ControllerStateType
import no.grblcommander.machine.session.CommandAcknowledgment
import no.grblcommander.machine.session.MachineSession
import no.grblcommander.machine.session.MachineSnapshot

/** The session could not determine whether a submitted line ran or received a reply. */
class CommandOutcomeUnknownException(cause: Exception) : IOException(
    "Controller command outcome unknown: ${cause.message}", cause,
)

internal class CommandWorkflow<T>(
    private val admission: (MachineSnapshot) -> Boolean = ::manualReady,
    private val work: suspend WorkflowCommands.() -> T,
) : ControllerOperation() {
    private val result = CompletableDeferred<T>()
    private var commands: WorkflowCommands? = null
    internal override fun canStart(snapshot: MachineSnapshot) = admission(snapshot)
    internal override val needsFreshReportAfterRetirement = true

    internal override suspend fun execute(scope: CoroutineScope, session: MachineSession, epoch: Long) {
        val dispatcher = WorkflowCommands(session, epoch)
        commands = dispatcher
        try {
            result.complete(dispatcher.run(scope, work))
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            result.completeExceptionally(failure)
        }
    }

    internal override fun retired(cause: Throwable?) {
        if (cause != null) {
            val failure = if (cause is CancellationException && commands?.lineOutcomeUnknown == true) {
                CommandOutcomeUnknownException(cause)
            } else cause
            result.completeExceptionally(failure)
        }
        commands = null
    }

    internal suspend fun awaitResult(): T {
        awaitFinished()
        return result.await()
    }
}

internal class WorkflowCommands(private val session: MachineSession, private val epoch: Long) {
    private val buffer = CommandBuffer(session, capacity = 1, epoch = epoch, canDispatch = { true },
        continueAfterRejection = true)
    private val sending = Mutex()
    private val reports = Channel<CommandResult>(1)
    var lineOutcomeUnknown = false
        private set

    val canSend: Boolean
        get() = session.normalCommandEpoch == epoch && session.state.value.protocolReady()

    suspend fun send(line: String): CommandAcknowledgment = sending.withLock {
        currentCoroutineContext().ensureActive()
        check(canSend) { "Workflow command correlation is unavailable" }
        buffer.enqueue(Command(CommandSource.Terminal, line = null, text = line))
        when (val report = reports.receive()) {
            is CommandResult.Reply -> report.acknowledgment
            is CommandResult.Interrupted -> {
                throw if (lineOutcomeUnknown) CommandOutcomeUnknownException(report.cause) else report.cause
            }
            else -> error("Expected a settled command result")
        }
    }

    suspend fun <T> run(scope: CoroutineScope, work: suspend WorkflowCommands.() -> T): T = buffer.use {
        buffer.bindReport { _, report, _ ->
            when (report) {
                CommandResult.Sent, CommandResult.UncertainWrite -> lineOutcomeUnknown = true
                is CommandResult.Reply -> {
                    lineOutcomeUnknown = false
                    reports.trySend(report).getOrThrow()
                }
                is CommandResult.Interrupted -> reports.trySend(report).getOrThrow()
            }
        }
        buffer.start(scope)
        work()
    }
}

private fun manualReady(snapshot: MachineSnapshot) = snapshot.protocolReady() &&
    snapshot.status?.state?.type in setOf(ControllerStateType.IDLE, ControllerStateType.ALARM, ControllerStateType.CHECK)
