package no.grblcommander.desktop.mode.mdi

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import no.grblcommander.core.commands.CommandSource
import no.grblcommander.core.controller.Controller
import no.grblcommander.core.controller.ControllerActionException
import no.grblcommander.desktop.mode.shared.ProgramEditor

class MdiMode(
    controller: Controller,
    reportFailure: (String, ControllerActionException) -> Unit = { _, _ -> },
) : ProgramEditor(controller, reportFailure, "mdi") {
    override val commandSource = CommandSource.MDI

    @Composable
    override fun Content() {
        Render(readOnly = false, showKeypads = true) {
            Text("MDI buffer", style = MaterialTheme.typography.titleMedium)
        }
    }
}
