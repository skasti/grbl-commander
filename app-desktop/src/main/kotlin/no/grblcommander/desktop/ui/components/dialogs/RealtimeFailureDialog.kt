package no.grblcommander.desktop.ui.components.dialogs

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import no.grblcommander.machine.session.RealtimeOutcome

internal data class RealtimeFailure(val action: String, val message: String)

internal fun realtimeFailure(action: String, outcome: RealtimeOutcome): RealtimeFailure? {
    val message = when (outcome) {
        is RealtimeOutcome.Success -> return null
        is RealtimeOutcome.Unavailable -> "The command was not sent. ${outcome.reason}"
        is RealtimeOutcome.Unconfirmed -> "The command outcome could not be confirmed. ${outcome.reason}"
    }
    return RealtimeFailure(action, message)
}

@Composable
internal fun RealtimeFailureDialog(failure: RealtimeFailure, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(failure.action) },
        text = { Text(failure.message) },
        confirmButton = { Button(onClick = onDismiss) { Text("OK") } },
    )
}
