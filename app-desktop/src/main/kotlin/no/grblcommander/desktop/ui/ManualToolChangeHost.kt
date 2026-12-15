package no.grblcommander.desktop.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.launch
import no.grblcommander.core.controller.Controller
import no.grblcommander.core.controller.GCodeOperation
import no.grblcommander.desktop.ui.components.dialogs.ToolChangeDialog
import no.grblcommander.desktop.ui.navigation.ScreenStack
import no.grblcommander.machine.protocol.ControllerStateType
import no.grblcommander.machine.session.RealtimeCommand
import no.grblcommander.machine.session.RealtimeOutcome

internal class ManualToolChangeHost {
    private var prompt by mutableStateOf<Prompt?>(null)

    fun show(operation: GCodeOperation, acknowledgment: Deferred<RealtimeOutcome>) {
        prompt = Prompt(operation, acknowledgment)
    }

    @Composable
    fun rememberDialog(controller: Controller, report: (String, RealtimeOutcome) -> Unit): ScreenStack? {
        // Stop can retire the operation before its firmware confirmation arrives.
        val window = rememberCoroutineScope()
        val current = prompt ?: return null
        val snapshot by controller.state.collectAsState()
        val active by controller.activeOperation.collectAsState()
        if (active !== current.operation || !snapshot.inState(ControllerStateType.TOOL)) {
            LaunchedEffect(current) { if (prompt === current) prompt = null }
            return null
        }
        LaunchedEffect(current) {
            val outcome = current.acknowledgment.await()
            current.acknowledged = outcome is RealtimeOutcome.Success
            current.busy = false
            report("Tool acknowledgment", outcome)
        }
        return remember(current) {
            val dialog = ToolChangeDialog(
                tool = current.operation.requestedTool(),
                canContinue = { !current.busy && current.acknowledged },
                canAbort = { !current.busy },
                onContinue = {
                    if (current.acknowledged && claim(current, controller)) window.launch {
                        report("Cycle Start", controller.sendRealtime(RealtimeCommand.CYCLE_START))
                        current.busy = false
                    }
                },
                onAbort = {
                    if (claim(current, controller)) window.launch {
                        report("Abort", controller.stop(current.operation))
                        current.busy = false
                    }
                },
            )
            ScreenStack(dialog)
        }
    }

    private fun claim(current: Prompt, controller: Controller): Boolean {
        if (current.busy || prompt !== current || controller.activeOperation.value !== current.operation ||
            !controller.state.value.inState(ControllerStateType.TOOL)
        ) return false
        current.busy = true
        return true
    }

    private class Prompt(val operation: GCodeOperation, val acknowledgment: Deferred<RealtimeOutcome>) {
        var busy by mutableStateOf(true)
        var acknowledged by mutableStateOf(false)
    }
}
