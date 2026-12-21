package no.grblcommander.core.controller

import kotlinx.coroutines.CancellationException
import no.grblcommander.core.commands.CommandOutcomeUnknownException
import no.grblcommander.core.controller.ControllerActionException.Reason
import no.grblcommander.machine.session.MachineSnapshot

/** Invocation rechecks admission and throws ControllerActionException on command failure. */
interface ControllerAction {
    val enabled: Boolean
    suspend operator fun invoke()
}

/** Availability is independent of the argument and rechecked on invocation. */
interface ParameterizedControllerAction<in T> {
    val enabled: Boolean
    suspend operator fun invoke(value: T)
}

internal class CommandAction(
    private val controller: Controller,
    private val command: String,
    private val admission: (MachineSnapshot) -> Boolean = ::manualReady,
) : ControllerAction {
    override val enabled: Boolean get() = commandEnabled(controller, admission)
    override suspend fun invoke() = executeCommand(controller, command, admission)
}

internal class ParameterizedCommandAction<T>(
    private val controller: Controller,
    private val command: (T) -> String,
    private val admission: (MachineSnapshot) -> Boolean = ::manualReady,
) : ParameterizedControllerAction<T> {
    override val enabled: Boolean get() = commandEnabled(controller, admission)
    override suspend fun invoke(value: T) = executeCommand(controller, command(value), admission)
}

private fun commandEnabled(controller: Controller, admission: (MachineSnapshot) -> Boolean): Boolean =
    controller.activeOperation.value == null && controller.statusIsFresh() && admission(controller.state.value)

private suspend fun executeCommand(controller: Controller, command: String, admission: (MachineSnapshot) -> Boolean) {
    val reply = try {
        controller.executeLine(command, admission)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        // CommandBuffer marks an attempted or completed handoff without a correlated reply.
        val reason = if (failure is CommandOutcomeUnknownException) Reason.UNCONFIRMED else Reason.NOT_SENT
        throw ControllerActionException(reason, failure.message ?: "Manual command failed", failure)
    }
    if (!reply.accepted) throw ControllerActionException(Reason.REJECTED, "error:${reply.errorCode}")
}

internal class DefaultControllerAction(
    private val available: () -> Boolean,
    private val request: suspend () -> Unit,
) : ControllerAction {
    override val enabled: Boolean get() = available()

    override suspend fun invoke() = request()
}
