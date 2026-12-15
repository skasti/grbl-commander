package no.grblcommander.desktop.ui.components.dialogs

import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import no.grblcommander.desktop.ui.navigation.BottomSoftKeySlot
import no.grblcommander.desktop.ui.navigation.Screen
import no.grblcommander.desktop.ui.navigation.SoftKeyDefinition
import no.grblcommander.machine.session.RealtimeOutcome

internal class RealtimeFailure(val action: String, val message: String)

internal fun realtimeFailure(action: String, outcome: RealtimeOutcome): RealtimeFailure? {
    val message = when (outcome) {
        is RealtimeOutcome.Success -> return null
        is RealtimeOutcome.Unavailable -> "The command was not sent. ${outcome.reason}"
        is RealtimeOutcome.Unconfirmed -> "The command outcome could not be confirmed. ${outcome.reason}"
    }
    return RealtimeFailure(action, message)
}

internal class RealtimeFailureDialog(
    private val failure: RealtimeFailure,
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
