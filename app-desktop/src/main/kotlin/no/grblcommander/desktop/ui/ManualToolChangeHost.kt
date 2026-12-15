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
    val operation = active as? GCodeOperation ?: return
    key(operation) {
        val progress by operation.progress.collectAsState()
        if (progress.phase != GCodeOperation.Phase.RUNNING) return@key
        val change = progress.toolChange ?: return@key
        key(change) {
            ToolChangePrompt(controller, operation, change, window, report)
        }
    }
}

@Composable
private fun ToolChangePrompt(
    controller: Controller,
    operation: GCodeOperation,
    change: ManualToolChange,
    window: CoroutineScope,
    report: (String, RealtimeOutcome) -> Unit,
) {
    var busy by remember { mutableStateOf(true) }
    var acknowledged by remember { mutableStateOf(false) }
    LaunchedEffect(change) {
        val result = controller.sendToolChange(operation, change, RealtimeCommand.TOOL_ACK)
        acknowledged = result is RealtimeOutcome.Success
        busy = false
        report("Tool acknowledgment", result)
    }

    val submit: (Boolean) -> Unit = action@{ abort ->
        if (busy || (!abort && !acknowledged)) return@action
        busy = true
        window.launch {
            try {
                val outcome = if (abort) controller.stop(operation, change)
                else controller.sendToolChange(operation, change, RealtimeCommand.CYCLE_START)
                report(if (abort) "Abort" else "Cycle Start", outcome)
            } finally {
                busy = false
            }
        }
    }

    ToolChangeDialog(
        tool = operation.requestedTool(),
        canContinue = !busy && acknowledged,
        canAbort = !busy,
        onContinue = { submit(false) },
        onAbort = { submit(true) },
    )
}
