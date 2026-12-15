package no.grblcommander.desktop.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import no.grblcommander.core.controller.Controller
import no.grblcommander.core.controller.GCodeOperation
import no.grblcommander.desktop.ui.components.dialogs.ToolChangeDialog
import no.grblcommander.machine.session.ManualToolChange
import no.grblcommander.machine.session.RealtimeCommand
import no.grblcommander.machine.session.RealtimeOutcome

@Composable
internal fun ManualToolChangeHost(
    controller: Controller,
    report: (String, RealtimeOutcome) -> Unit,
) {
    // Stop can retire the operation before its firmware confirmation arrives.
    val window = rememberCoroutineScope()
    val active by controller.activeOperation.collectAsState()
    val operation = active as? GCodeOperation
    if (operation != null) {
        key(operation) {
            val progress by operation.progress.collectAsState()
            val change = progress.toolChange
            if (progress.phase == GCodeOperation.Phase.RUNNING && change != null) {
                key(change) {
                    val prompt = remember { ToolChangePrompt(controller, operation, change, window, report) }
                    LaunchedEffect(prompt) { prompt.acknowledge() }
                    ToolChangeDialog(
                        tool = operation.requestedTool(),
                        canContinue = prompt.canContinue,
                        canAbort = !prompt.busy,
                        onContinue = prompt::resume,
                        onAbort = prompt::abort,
                    )
                }
            }
        }
    }
}

private class ToolChangePrompt(
    private val controller: Controller,
    private val operation: GCodeOperation,
    private val change: ManualToolChange,
    private val window: CoroutineScope,
    private val report: (String, RealtimeOutcome) -> Unit,
) {
    var busy by mutableStateOf(true)
        private set
    private var acknowledged by mutableStateOf(false)
    val canContinue get() = !busy && acknowledged

    suspend fun acknowledge() {
        val result = controller.sendToolChange(operation, change, RealtimeCommand.TOOL_ACK)
        acknowledged = result is RealtimeOutcome.Success
        busy = false
        report("Tool acknowledgment", result)
    }

    fun resume() {
        if (canContinue) submit("Cycle Start") {
            controller.sendToolChange(operation, change, RealtimeCommand.CYCLE_START)
        }
    }

    fun abort() {
        if (!busy) submit("Abort") { controller.stop(operation, change) }
    }

    private fun submit(name: String, action: suspend () -> RealtimeOutcome) {
        busy = true
        window.launch {
            try {
                report(name, action())
            } finally {
                busy = false
            }
        }
    }
}
