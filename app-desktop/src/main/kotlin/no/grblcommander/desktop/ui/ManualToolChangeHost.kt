package no.grblcommander.desktop.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import no.grblcommander.core.controller.Controller
import no.grblcommander.desktop.ui.components.dialogs.ToolChangeDialog
import no.grblcommander.desktop.ui.navigation.ScreenStack
import no.grblcommander.machine.protocol.ControllerStateType
import no.grblcommander.machine.session.MachineSnapshot
import no.grblcommander.machine.session.RealtimeCommand
import no.grblcommander.machine.session.RealtimeOutcome

internal class ManualToolChangeHost {
    private var prompt by mutableStateOf<Prompt?>(null)

    fun show(tool: String?, acknowledgment: Deferred<RealtimeOutcome>) {
        prompt = Prompt(tool, acknowledgment)
    }

    @Composable
    fun rememberDialog(controller: Controller, report: (String, RealtimeOutcome) -> Unit): ScreenStack? {
        // Stop can retire the operation before its firmware confirmation arrives.
        // Keep Stop's session wait off Skiko's flush dispatcher. The session can
        // resume a waiting collector while it holds the lock that Stop needs.
        val window = rememberCoroutineScope { Dispatchers.Main }
        val current = prompt ?: return null
        val snapshot by controller.state.collectAsState(context = Dispatchers.Main)
        if (!snapshot.changingTool()) {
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
                tool = current.tool,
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
                        report("Abort", controller.stop())
                        current.busy = false
                    }
                },
            )
            ScreenStack(dialog)
        }
    }

    private fun claim(current: Prompt, controller: Controller): Boolean {
        if (current.busy || prompt !== current || !controller.state.value.changingTool()) return false
        current.busy = true
        return true
    }

    private fun MachineSnapshot.changingTool() =
        connection == MachineSnapshot.Connection.CONNECTED && inState(ControllerStateType.TOOL)

    private class Prompt(val tool: String?, val acknowledgment: Deferred<RealtimeOutcome>) {
        var busy by mutableStateOf(true)
        var acknowledged by mutableStateOf(false)
    }
}
