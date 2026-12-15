package no.grblcommander.desktop.mode.shared

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import java.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import no.grblcommander.core.commands.CommandSource
import no.grblcommander.core.controller.Controller
import no.grblcommander.core.controller.ControllerAction
import no.grblcommander.core.controller.GCodeOperation
import no.grblcommander.desktop.ui.components.controls.DigitalReadout
import no.grblcommander.desktop.ui.components.controls.KeyCluster
import no.grblcommander.desktop.ui.components.controls.KeyClusterState
import no.grblcommander.desktop.ui.components.controls.Keymaps
import no.grblcommander.desktop.ui.components.controls.editor.GCodeEditor
import no.grblcommander.desktop.ui.components.controls.editor.GCodeLineDecorations
import no.grblcommander.desktop.ui.components.controls.editor.Render
import no.grblcommander.desktop.ui.components.dialogs.controllerResetDialog
import no.grblcommander.desktop.ui.layout.LocalGridUnit
import no.grblcommander.desktop.ui.navigation.*
import no.grblcommander.desktop.ui.rememberCurrentTime
import no.grblcommander.machine.protocol.ControllerStateType
import no.grblcommander.machine.session.CommandAcknowledgment
import no.grblcommander.machine.session.MachineSnapshot
import no.grblcommander.machine.session.MachineSnapshot.Connection
import no.grblcommander.machine.session.RealtimeOutcome

abstract class ProgramEditor(
    private val controller: Controller,
    private val reportRealtimeOutcome: (String, RealtimeOutcome) -> Unit,
    private val tag: String,
) : Screen<Unit>(Unit) {
    protected val editor = GCodeEditor()
    protected abstract val commandSource: CommandSource?
    protected var running by mutableStateOf(false)
        private set

    protected fun replaceSource(lines: List<String>) {
        editor.replaceSource(lines)
        operation = null
        controlError = null
    }

    private var operation by mutableStateOf<GCodeOperation?>(null)
    private var connectionState by mutableStateOf(controller.state.value)
    private var fresh by mutableStateOf(false)
    private var busy by mutableStateOf(false)
    private var homeEnabled by mutableStateOf(false)
    private var unlockEnabled by mutableStateOf(false)
    private var resumeEnabled by mutableStateOf(false)
    private var holdEnabled by mutableStateOf(false)
    private var resetEnabled by mutableStateOf(false)
    private var dispatchPaused by mutableStateOf(false)
    private var scope: CoroutineScope? = null
    private var controlPending by mutableStateOf(false)
    private var cycleStartPending by mutableStateOf(false)
    private val controlsBusy get() = controlPending || cycleStartPending
    private var controlError by mutableStateOf<String?>(null)
    private val connected get() = connectionState.connection == Connection.CONNECTED

    protected open val programKeys: Map<RightSoftKeySlot, SoftKeyDefinition> = emptyMap()
    private val pages by lazy {
        SoftKeyPages(
            listOf(editor.rightKeys + programKeys, editor.presentationKeys),
            RightSoftKeySlot.R8,
            nextLabel = "💄\nPresentation Options",
        )
    }
    override val rightKeys get() = pages.keys

    override val bottomKeys = mapOf(
        BottomSoftKeySlot.F1 to SoftKeyDefinition(
            "▶️\nCycle Start", action = ::cycleStart, enabled = ::canCycleStart, repeatable = false,
        ),
        BottomSoftKeySlot.F2 to SoftKeyDefinition(
            "⏸️\nFeed Hold (!)", action = { control("Feed Hold") { controller.feedHold() } },
            enabled = { holdEnabled && !controlsBusy }, repeatable = false,
        ),
        BottomSoftKeySlot.F5 to manualCommand("Home", controller.home) { homeEnabled },
        BottomSoftKeySlot.F6 to manualCommand("Unlock", controller.unlock) { unlockEnabled },
        BottomSoftKeySlot.F7 to SoftKeyDefinition(
            "🔄\nSoft Reset", action = ::confirmReset,
            enabled = { resetEnabled && !controlsBusy }, repeatable = false,
        ),
    )

    private var manualPending by mutableStateOf(false)

    private fun manualCommand(
        name: String,
        command: ControllerAction<CommandAcknowledgment>,
        enabled: () -> Boolean,
    ) = SoftKeyDefinition(
        name,
        enabled = { enabled() && !controlsBusy && !manualPending },
        repeatable = false,
        action = {
            scope?.launch(Dispatchers.Main.immediate) {
                manualPending = true
                controlError = null
                try {
                    val reply = command()
                    if (!reply.accepted) controlError = "$name rejected (error:${reply.errorCode})"
                } catch (failure: Exception) {
                    ensureActive()
                    controlError = "$name failed or outcome unknown. ${failure.message.orEmpty()}"
                } finally {
                    manualPending = false
                }
            }
        },
    )

    private val requestsRealtimeCycleStart get() =
        dispatchPaused || connectionState.inState(ControllerStateType.HOLD)

    private fun canCycleStart(): Boolean =
        if (requestsRealtimeCycleStart) {
            resumeEnabled && !cycleStartPending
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
        !state.inState(ControllerStateType.IDLE) -> "Cycle Start requires the controller to be Idle."
        commandSource == null -> "Open a program before starting."
        editor.source.isEmpty() -> "Press Enter to add a line before starting."
        else -> null
    }

    private fun cycleStart() {
        if (screenStack.top !== this || !canCycleStart()) return
        if (requestsRealtimeCycleStart) {
            control("Cycle Start", cycleStarting = true) { controller.cycleStart() }
            return
        }
        controlError = null
        try {
            val run = GCodeOperation(editor.source, commandSource ?: return)
            controller.run(run)
            operation = run
            running = controller.activeOperation.value === run
            if (running) editor.readOnly = true
        } catch (failure: Exception) {
            controlError = failure.message ?: "Unable to start program"
        }
    }

    private fun confirmReset() {
        if (!controller.reset.enabled || screenStack.top !== this) return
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
    protected fun Render(readOnly: Boolean, showKeypads: Boolean, header: @Composable () -> Unit) {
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
            homeEnabled = controller.home.enabled
            unlockEnabled = controller.unlock.enabled
            resumeEnabled = controller.cycleStart.enabled
            holdEnabled = controller.feedHold.enabled
            resetEnabled = controller.reset.enabled
            busy = active != null
            dispatchPaused = editingLocked && progress?.dispatchPaused == true
            running = editingLocked
            editor.readOnly = readOnly || editingLocked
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
        Workspace(
            editor, controller, tag, showKeypads,
            decorations = GCodeLineDecorations(executingLine, sentLine),
        ) {
            header()
            progress?.let {
                Text(operationStatus(it, executingLine, time), Modifier.testTag("$tag-operation-status"),
                    style = MaterialTheme.typography.bodySmall)
            }
            if (commandSource != null && !editingLocked && !currentConnection.inState(ControllerStateType.HOLD)) {
                startBlockReason(currentConnection)?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall)
                }
            }
            controlError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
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
            GCodeOperation.Phase.READY -> "Starting"
            GCodeOperation.Phase.RUNNING -> {
                val label = if (connectionState.inState(ControllerStateType.HOLD)) "Held" else "Running"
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

@Composable
private fun Workspace(
    editor: GCodeEditor,
    controller: Controller,
    tag: String,
    showKeypads: Boolean,
    decorations: GCodeLineDecorations,
    header: @Composable () -> Unit,
) {
    val letters = remember(editor) { KeyClusterState(Keymaps.code) }
    val numbers = remember(editor) { KeyClusterState(Keymaps.numPlus) }
    Surface(Modifier.fillMaxSize()) {
        BoxWithConstraints(Modifier.fillMaxSize().testTag("$tag-workspace")) {
            val droHeight = maxHeight * .40f
            val droWidth = droHeight * (4f / 3f)
            val gridUnit = LocalGridUnit.current
            Row(Modifier.fillMaxSize().padding(horizontal = 12.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                Column(Modifier.weight(1f).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    header()
                    editor.Render(
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                        decorations = decorations,
                    )
                }
                Column(
                    Modifier.fillMaxHeight(),
                    horizontalAlignment = Alignment.End,
                    verticalArrangement = Arrangement.SpaceBetween,
                ) {
                    DigitalReadout(controller, Modifier.size(droWidth, droHeight).testTag("$tag-dro"))
                    if (showKeypads) {
                        Row(horizontalArrangement = Arrangement.spacedBy(gridUnit)) {
                            KeyCluster(letters, editor::onKeypadAction)
                            KeyCluster(numbers, editor::onKeypadAction)
                        }
                    }
                }
            }
        }
    }
}
