package no.grblcommander.desktop.mode.mdi

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import no.grblcommander.core.commands.CommandSource
import no.grblcommander.desktop.mode.shared.ProgramEditor
import no.grblcommander.desktop.ui.ComposableController

internal class MdiMode(
    controller: ComposableController,
) : ProgramEditor(controller, "mdi") {
    override val commandSource = CommandSource.MDI

    @Composable
    override fun Content() {
        Render(readOnly = false, showKeypads = true) {
            Text("MDI buffer", style = MaterialTheme.typography.titleMedium)
        }
    }
}
