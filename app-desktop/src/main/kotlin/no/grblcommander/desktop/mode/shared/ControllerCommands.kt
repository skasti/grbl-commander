package no.grblcommander.desktop.mode.shared

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import no.grblcommander.core.controller.ControllerAction
import no.grblcommander.core.controller.ControllerActionException
import no.grblcommander.desktop.ui.components.dialogs.controllerResetDialog
import no.grblcommander.desktop.ui.navigation.Screen
import no.grblcommander.desktop.ui.navigation.SoftKeyDefinition

internal class ControllerCommands(
    private val screen: Screen<*>,
    private val reportFailure: (String, ControllerActionException) -> Unit,
    private val scope: () -> CoroutineScope?,
) {
    fun key(
        name: String,
        command: ControllerAction,
        label: String = name,
        allowed: () -> Boolean = { true },
    ) = SoftKeyDefinition(
        label,
        action = { run(name, command) },
        enabled = { command.enabled && allowed() },
        repeatable = false,
    )

    fun resetKey(reset: ControllerAction) = SoftKeyDefinition(
        "🔄\nSoft Reset",
        enabled = { reset.enabled },
        repeatable = false,
        action = {
            if (reset.enabled && screen.screenStack.top === screen) {
                controllerResetDialog().open(screen) { confirmed ->
                    if (confirmed) run("Soft Reset", reset)
                }
            }
        },
    )

    fun run(name: String, command: ControllerAction) {
        if (screen.screenStack.top !== screen) return
        // The Skiko composition dispatcher can resume inline on a controller thread.
        scope()?.launch(Dispatchers.Main) {
            try {
                command()
            } catch (failure: ControllerActionException) {
                reportFailure(name, failure)
            }
        }
    }
}
