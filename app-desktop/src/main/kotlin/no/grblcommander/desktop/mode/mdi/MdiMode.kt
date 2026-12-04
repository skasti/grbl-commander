package no.grblcommander.desktop.mode.mdi

import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import java.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import no.grblcommander.core.commands.CommandSource
import no.grblcommander.core.controller.Controller
import no.grblcommander.core.controller.GCodeOperation
import no.grblcommander.machine.session.MachineSnapshot
import no.grblcommander.desktop.ui.components.dialogs.controllerResetDialog
import no.grblcommander.desktop.ui.rememberCurrentTime
import no.grblcommander.desktop.ui.components.controls.KeyCluster
import no.grblcommander.desktop.ui.components.controls.KeyClusterState
import no.grblcommander.desktop.ui.components.controls.Keymaps
import no.grblcommander.desktop.ui.components.controls.editor.GCodeEditor
import no.grblcommander.desktop.ui.components.controls.editor.GCodeLineDecorations
import no.grblcommander.desktop.ui.components.controls.editor.Render
import no.grblcommander.desktop.ui.layout.LocalGridUnit
import no.grblcommander.desktop.ui.layout.ShellColors
import no.grblcommander.desktop.ui.navigation.*
import no.grblcommander.machine.protocol.ControllerStateType
import no.grblcommander.machine.session.MachineSnapshot.Connection
import no.grblcommander.machine.session.RealtimeCommand
import no.grblcommander.machine.session.RealtimeOutcome

class MdiMode(
    private val controller: Controller,
    private val reportRealtimeOutcome: (String, RealtimeOutcome) -> Unit = { _, _ -> },
) : Screen<Unit>(Unit) {
    private val editor = GCodeEditor()
    private val letters = KeyClusterState(Keymaps.code)
    private val numbers = KeyClusterState(Keymaps.numPlus)

    private var operation by mutableStateOf<GCodeOperation?>(null)
    private var connectionState by mutableStateOf(controller.state.value)
    private var fresh by mutableStateOf(false)
    private var busy by mutableStateOf(false)
    private var dispatchPaused by mutableStateOf(false)
    private var scope: CoroutineScope? = null
    private var controlPending by mutableStateOf(false)
    private var cycleStartPending by mutableStateOf(false)
    private val controlsBusy get() = controlPending || cycleStartPending
    private var controlError by mutableStateOf<String?>(null)
    private val connected get() = connectionState.connection == Connection.CONNECTED

    override val rightKeys = editor.rightKeys

    override val bottomKeys = editor.bottomKeys + mapOf(
        BottomSoftKeySlot.F1 to SoftKeyDefinition(
            "▶️\nCycle Start", action = ::cycleStart, enabled = ::canCycleStart, repeatable = false,
        ),
        BottomSoftKeySlot.F2 to SoftKeyDefinition(
            "⏸️\nFeed Hold (!)", action = { control("Feed Hold") { controller.sendRealtime(RealtimeCommand.FEED_HOLD) } },
            enabled = { connected && !controlsBusy }, repeatable = false,
        ),
        BottomSoftKeySlot.F3 to SoftKeyDefinition(
            "🔄\nSoft Reset", action = ::confirmReset,
            enabled = { connected && !controlsBusy &&
                !connectionState.resetInProgress }, repeatable = false,
        ),
    )
    private val requestsRealtimeCycleStart get() =
        dispatchPaused || connectionState.status?.state?.type == ControllerStateType.HOLD

    private fun canCycleStart(): Boolean =
        if (requestsRealtimeCycleStart) {
            connected && !cycleStartPending && connectionState.status?.state?.type != ControllerStateType.RUN
        } else {
            !controlsBusy && startBlockReason(connectionState) == null
        }

    private fun startBlockReason(state: MachineSnapshot): String? = when {
        !connected -> "Controller is disconnected."
        busy -> "A machine operation still owns the command stream."
        !fresh -> "Waiting for a fresh controller status report."
        state.resetRequired -> "Controller reset is required before sending commands."
        !state.normalCommandsSynchronized -> "Waiting for command responses to synchronize."
        state.alarmCode != null -> "Controller alarm blocks Cycle Start."
        state.status?.state?.type != ControllerStateType.IDLE -> "Cycle Start requires the controller to be Idle."
        editor.source.isEmpty() -> "Press Enter to add a line before starting."
        else -> null
    }

    private fun cycleStart() {
        if (screenStack.top !== this || !canCycleStart()) return
        if (requestsRealtimeCycleStart) {
            control("Cycle Start", cycleStarting = true) { controller.sendRealtime(RealtimeCommand.CYCLE_START) }
            return
        }
        controlError = null
        try {
            val run = GCodeOperation(editor.source, CommandSource.MDI)
            controller.run(run)
            operation = run
            editor.readOnly = run.progress.value.phase == GCodeOperation.Phase.RUNNING
        } catch (failure: Exception) {
            controlError = failure.message ?: "Unable to start MDI"
        }
    }

    private fun confirmReset() {
        if (!connected || screenStack.top !== this) return
        controllerResetDialog().open(this) { confirmed ->
            if (confirmed) control("Soft Reset") { controller.reset() }
        }
    }

    private fun control(name: String, cycleStarting: Boolean = false, action: suspend () -> RealtimeOutcome) {
        val activeScope = scope ?: return
        val pending = if (cycleStarting) cycleStartPending else controlsBusy
        if (pending || screenStack.top !== this) return
        if (cycleStarting) cycleStartPending = true else controlPending = true
        controlError = null
        // The Skiko composition dispatcher can resume inline on a controller thread.
        activeScope.launch(Dispatchers.Main) {
            try {
                reportRealtimeOutcome(name, action())
            } finally {
                if (cycleStarting) cycleStartPending = false else controlPending = false
            }
        }
    }

    @Composable
    override fun Content() {
        val currentConnection by controller.state.collectAsState(context = Dispatchers.Main)
        val active by controller.activeOperation.collectAsState(context = Dispatchers.Main)
        val time = rememberCurrentTime()
        val statusFresh = controller.statusIsFresh()
        val run = operation
        val progress = run?.progress?.collectAsState(context = Dispatchers.Main)?.value
        val editingLocked = run != null && active === run
        SideEffect {
            connectionState = currentConnection
            fresh = statusFresh
            busy = active != null
            dispatchPaused = editingLocked && progress?.dispatchPaused == true
            editor.readOnly = editingLocked
        }
        val compositionScope = rememberCoroutineScope()
        DisposableEffect(compositionScope) {
            scope = compositionScope
            onDispose { scope = null }
        }
        val executingLine = progress?.executing?.takeIf { editingLocked && statusFresh && controller.activeOperation.value === run }
        val sentLine = progress?.sent?.takeIf { line ->
            val index = line - 1
            val sentSource = run.lines.getOrNull(index)
            sentSource != null && sentSource == editor.source.getOrNull(index)
        }
        Surface(Modifier.fillMaxSize()) {
            BoxWithConstraints(Modifier.fillMaxSize().testTag("mdi-workspace")) {
                val droHeight = maxHeight * .40f
                val droWidth = droHeight * (4f / 3f)
                val gridUnit = LocalGridUnit.current
                Row(Modifier.fillMaxSize().padding(horizontal = 12.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    Column(Modifier.weight(1f).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("MDI buffer", style = MaterialTheme.typography.titleMedium)
                        progress?.let {
                            Text(operationStatus(it, executingLine, time), Modifier.testTag("mdi-operation-status"),
                                style = MaterialTheme.typography.bodySmall)
                        }
                        if (!editingLocked && currentConnection.status?.state?.type != ControllerStateType.HOLD) {
                            startBlockReason(currentConnection)?.let {
                                Text(it, style = MaterialTheme.typography.bodySmall)
                            }
                        }
                        controlError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                        editor.Render(
                            modifier = Modifier.weight(1f).fillMaxWidth(),
                            decorations = GCodeLineDecorations(executingLine, sentLine),
                        )
                    }
                    Column(
                        Modifier.fillMaxHeight(),
                        horizontalAlignment = Alignment.End,
                        verticalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Box(
                            Modifier.size(droWidth, droHeight).testTag("mdi-dro")
                                .border(1.dp, ShellColors.accent, RoundedCornerShape(6.dp)),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text("DRO", style = MaterialTheme.typography.titleMedium)
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(gridUnit)) {
                            KeyCluster(letters, editor::onKeypadAction)
                            KeyCluster(numbers, editor::onKeypadAction)
                        }
                    }
                }
            }
        }
    }

    private fun operationStatus(progress: GCodeOperation.Progress, executingLine: Int?, now: Instant): String {
        val position = executingLine?.let { line ->
            val elapsed = progress.executingLineChangedAt?.let {
                val millis = java.time.Duration.between(it, now).toMillis().coerceAtLeast(0)
                " · ~${millis / 1000.0} s"
            }.orEmpty()
            "Executing line $line$elapsed"
        } ?: "Active line unknown"
        val dispatch = progress.sent?.let { line ->
            if (line == progress.acknowledged) " · Line $line accepted" else " · Line $line sent"
        }.orEmpty()
        return when (progress.phase) {
            GCodeOperation.Phase.READY -> "Starting MDI"
            GCodeOperation.Phase.RUNNING -> {
                val label = if (connectionState.status?.state?.type == ControllerStateType.HOLD) "Held" else "Running"
                "$label · $position$dispatch"
            }
            GCodeOperation.Phase.COMPLETED -> "Completed"
            GCodeOperation.Phase.FAILED -> "Line ${progress.failedLine} rejected (${progress.error})"
            GCodeOperation.Phase.INTERRUPTED -> buildString {
                append("Interrupted · completion unknown")
                progress.uncertainWrite?.let { append(" · write uncertain at line $it") }
                progress.error?.let { append(" · $it") }
            }
        }
    }
}
