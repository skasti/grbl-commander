package no.grblcommander.desktop.ui.components.dialogs

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp
import no.grblcommander.desktop.ui.navigation.BottomSoftKeySlot
import no.grblcommander.desktop.ui.navigation.Screen
import no.grblcommander.desktop.ui.navigation.SoftKeyDefinition

internal class ToolChangeDialog(
    private val tool: String?,
    private val canContinue: () -> Boolean,
    private val canAbort: () -> Boolean,
    private val onContinue: () -> Unit,
    private val onAbort: () -> Unit,
) : Screen<Unit>(Unit) {
    override val bottomKeys = mapOf(
        BottomSoftKeySlot.F1 to SoftKeyDefinition("Cycle Start", action = onContinue, enabled = canContinue, repeatable = false),
        BottomSoftKeySlot.F7 to SoftKeyDefinition("Abort", action = onAbort, enabled = canAbort, repeatable = false),
    )

    @Composable override fun Content() {
        BaseDialog("Manual Tool Change") {
            val instruction = tool?.let { "Install tool $it" } ?: "Install the requested tool."
            Text("$instruction\n\nPress Cycle Start when the tool change is complete.")
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                Button(onClick = onContinue, enabled = canContinue()) { Text("F1  Cycle Start") }
                OutlinedButton(onClick = onAbort, enabled = canAbort()) { Text("F7  Abort") }
            }
        }
    }
}
