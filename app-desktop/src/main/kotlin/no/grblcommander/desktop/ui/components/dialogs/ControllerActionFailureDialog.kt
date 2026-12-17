package no.grblcommander.desktop.ui.components.dialogs

import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import no.grblcommander.core.controller.ControllerActionException
import no.grblcommander.desktop.ui.navigation.BottomSoftKeySlot
import no.grblcommander.desktop.ui.navigation.Screen
import no.grblcommander.desktop.ui.navigation.SoftKeyDefinition

internal class ControllerActionFailure(val action: String, failure: ControllerActionException) {
    val message = when (failure.reason) {
        ControllerActionException.Reason.NOT_SENT -> "The command was not sent. ${failure.message}"
        ControllerActionException.Reason.REJECTED -> "$action rejected (${failure.message})"
        ControllerActionException.Reason.UNCONFIRMED -> "The command outcome could not be confirmed. ${failure.message}"
    }
}

internal class ControllerActionFailureDialog(
    private val failure: ControllerActionFailure,
    private val onDismiss: () -> Unit,
) : Screen<Unit>(Unit) {
    override val bottomKeys = mapOf(
        BottomSoftKeySlot.F8 to SoftKeyDefinition("Dismiss", action = onDismiss, repeatable = false),
    )

    @Composable override fun Content() {
        BaseDialog(failure.action) {
            Text(failure.message)
            Button(onClick = onDismiss) { Text("OK") }
        }
    }
}
