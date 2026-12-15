package no.grblcommander.desktop.ui.components.dialogs

import androidx.compose.foundation.focusable
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type

@Composable
internal fun ToolChangeDialog(
    tool: String?,
    canContinue: Boolean,
    canAbort: Boolean,
    onContinue: () -> Unit,
    onAbort: () -> Unit,
) {
    val focus = remember { FocusRequester() }
    val held = remember { mutableSetOf<Key>() }
    AlertDialog(
        onDismissRequest = {},
        modifier = Modifier.onPreviewKeyEvent { event ->
            if (event.key != Key.F1 && event.key != Key.F7) return@onPreviewKeyEvent false
            if (event.type == KeyEventType.KeyUp) held.remove(event.key)
            else if (event.type == KeyEventType.KeyDown && held.add(event.key) &&
                !event.isShiftPressed && !event.isAltPressed && !event.isCtrlPressed && !event.isMetaPressed
            ) {
                if (event.key == Key.F1 && canContinue) onContinue()
                if (event.key == Key.F7 && canAbort) onAbort()
            }
            true
        }.focusRequester(focus).focusable(),
        title = { Text("Manual Tool Change") },
        text = {
            val instruction = tool?.let { "Install tool $it" } ?: "Install the requested tool."
            Text("$instruction\n\nPress Cycle Start when the tool change is complete.")
        },
        confirmButton = {
            Button(onClick = onContinue, enabled = canContinue) { Text("F1  Cycle Start") }
        },
        dismissButton = {
            OutlinedButton(onClick = onAbort, enabled = canAbort) {
                Text("F7  Abort", color = MaterialTheme.colorScheme.error)
            }
        },
    )
    LaunchedEffect(focus) { focus.requestFocus() }
}
