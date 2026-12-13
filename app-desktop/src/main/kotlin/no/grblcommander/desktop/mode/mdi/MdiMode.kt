package no.grblcommander.desktop.mode.mdi

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import no.grblcommander.core.commands.CommandSource
import no.grblcommander.core.controller.Controller
import no.grblcommander.desktop.mode.shared.ProgramEditor
import no.grblcommander.machine.session.RealtimeOutcome

class MdiMode(
    controller: Controller,
    reportRealtimeOutcome: (String, RealtimeOutcome) -> Unit = { _, _ -> },
) : ProgramEditor(controller, reportRealtimeOutcome, "mdi") {
    override val commandSource = CommandSource.MDI

    @Composable
    override fun Content() {
        Render(readOnly = false, showKeypads = true) {
            Text("MDI buffer", style = MaterialTheme.typography.titleMedium)
        }
    }
}
