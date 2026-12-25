package no.grblcommander.desktop.mode.shared

import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import no.grblcommander.core.commands.CommandSource
import no.grblcommander.core.controller.GCodeOperation
import no.grblcommander.desktop.ui.ComposableController
import no.grblcommander.desktop.ui.appendVolatileContent
import no.grblcommander.desktop.ui.components.controls.*
import no.grblcommander.desktop.ui.components.controls.editor.GCodeEditor
import no.grblcommander.desktop.ui.components.controls.editor.GCodeLineDecorations
import no.grblcommander.desktop.ui.components.controls.editor.Render
import no.grblcommander.desktop.ui.layout.LocalGridUnit
import no.grblcommander.desktop.ui.navigation.*
import no.grblcommander.desktop.ui.rememberCurrentTime
import no.grblcommander.desktop.ui.volatileContent
import no.grblcommander.machine.protocol.ControllerStateType
import no.grblcommander.machine.session.MachineSnapshot
import no.grblcommander.machine.session.MachineSnapshot.Connection
import java.time.Instant

internal abstract class ProgramEditor(
    private val controller: ComposableController,
    private val tag: String,
) : Screen<Unit>(Unit) {
    protected val editor = GCodeEditor()
    protected abstract val commandSource: CommandSource?
    protected val running get() = editor.editingLocked

    protected fun replaceSource(lines: List<String>) {
        editor.replaceSource(lines)
        operation = null
        startError = null
    }

    private var operation by mutableStateOf<GCodeOperation?>(null)
    private var connectionState by mutableStateOf(controller.state.value)
    private var fresh by mutableStateOf(false)
    private var busy by mutableStateOf(false)
    private var dispatchPaused by mutableStateOf(false)
    private var startError by mutableStateOf<String?>(null)
    private val connected get() = connectionState.connection == Connection.CONNECTED

    protected open val programKeys: Map<RightSoftKeySlot, SoftKeyDefinition> = emptyMap()
    private val rightPages by lazy {
        SoftKeyPages(
            listOf(editor.rightKeys + programKeys, editor.presentationKeys),
            RightSoftKeySlot.R8,
            nextLabel = "💄\nPresentation Options",
        )
    }
    override val rightKeys get() = rightPages.keys

    private val operationKeys = mapOf(
        BottomSoftKeySlot.F1 to SoftKeyDefinition(
            "▶️\nCycle Start", action = ::cycleStart, enabled = ::canCycleStart, repeatable = false,
        ),
        BottomSoftKeySlot.F2 to controller.feedHold.softKey("⏸️\nFeed Hold (!)"),
        BottomSoftKeySlot.F5 to controller.home.softKey(),
        BottomSoftKeySlot.F6 to controller.unlock.softKey(),
        BottomSoftKeySlot.F7 to controller.reset.softKey("🔄\nSoft Reset"),
    )

    private val bottomPages = SoftKeyPages(
        listOf(operationKeys, mapOf(
            BottomSoftKeySlot.F1 to editor.softKeys.selectLines,
            BottomSoftKeySlot.F2 to editor.softKeys.copy,
        )),
        BottomSoftKeySlot.F8,
        nextLabel = "Edit tools",
    )

    override val bottomKeys by derivedStateOf {
        val keys = bottomPages.keys.definitions()
        if (bottomPages.pageIndex == 1 && editor.selecting) {
            keys[BottomSoftKeySlot.F1] = editor.softKeys.cancelSelection
            editor.copySelection?.range?.let { range ->
                keys[BottomSoftKeySlot.F2] = editor.softKeys.copy.copy(label = "Copy\n(${range.last - range.first + 1})")
            }
        }
        keys[BottomSoftKeySlot.F8] = keys.getValue(BottomSoftKeySlot.F8).copy(
            enabled = { !running }, action = ::toggleEditTools,
        )
        keys
    }

    private fun toggleEditTools() {
        if (running) return
        if (bottomPages.pageIndex == 1) editor.clearSelection()
        bottomPages.next()
    }

    private fun updateEditorAccess(readOnly: Boolean, editingLocked: Boolean) {
        editor.updateAccess(readOnly, editingLocked)
        if (editingLocked && bottomPages.pageIndex != 0) bottomPages.next()
    }

    private val requestsRealtimeCycleStart get() =
        dispatchPaused || connectionState.inState(ControllerStateType.HOLD)

    private fun canCycleStart(): Boolean =
        if (requestsRealtimeCycleStart) {
            controller.cycleStart.enabled
        } else {
            startBlockReason(connectionState) == null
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
        startError = null
        if (requestsRealtimeCycleStart) {
            controller.cycleStart.request()
            return
        }
        try {
            val run = GCodeOperation(editor.source, commandSource ?: return)
            controller.run(run)
            operation = run
            if (controller.activeOperation.value === run) updateEditorAccess(editor.readOnly, editingLocked = true)
        } catch (failure: Exception) {
            startError = failure.message ?: "Unable to start program"
        }
    }

    @Composable
    protected fun Render(
        readOnly: Boolean,
        showKeypads: Boolean,
        filename: String? = null,
        header: @Composable () -> Unit,
    ) {
        val currentConnection by controller.state.collectAsState(context = Dispatchers.Main)
        val active by controller.activeOperation.collectAsState(context = Dispatchers.Main)
        val time = rememberCurrentTime()
        val statusFresh = controller.statusIsFresh()
        val run = operation
        val progress = run?.progress?.collectAsState(context = Dispatchers.Main)?.value
        val editingLocked = run != null && active === run
        // Shift+click can start a range directly from the machine controls.
        LaunchedEffect(editor.selecting) {
            if (editor.selecting && bottomPages.pageIndex == 0) toggleEditTools()
        }
        SideEffect {
            connectionState = currentConnection
            fresh = statusFresh
            busy = active != null
            dispatchPaused = editingLocked && progress?.dispatchPaused == true
            updateEditorAccess(readOnly, editingLocked)
        }
        val executingLine = progress?.executing?.takeIf { editingLocked && statusFresh && controller.activeOperation.value === run }
        val sentLine = progress?.sent?.takeIf { line ->
            val index = line - 1
            val sentSource = run.lines.getOrNull(index)
            sentSource != null && sentSource == editor.source.getOrNull(index)
        }
        Workspace(
            this, editor, controller, tag, showKeypads, filename,
            decorations = GCodeLineDecorations(executingLine, sentLine),
        ) {
            header()
            progress?.let {
                val status = operationStatus(it, executingLine, time)
                Text(status, Modifier.testTag("$tag-operation-status").volatileContent(status),
                    style = MaterialTheme.typography.bodySmall)
            }
            if (commandSource != null && !editingLocked && !currentConnection.inState(ControllerStateType.HOLD)) {
                startBlockReason(currentConnection)?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall)
                }
            }
            startError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        }
    }

    private fun operationStatus(progress: GCodeOperation.Progress, executingLine: Int?, now: Instant): AnnotatedString =
        buildAnnotatedString {
            when (progress.phase) {
                GCodeOperation.Phase.READY -> append("Starting")
                GCodeOperation.Phase.RUNNING -> {
                    append(if (connectionState.inState(ControllerStateType.HOLD)) "Held" else "Running")
                    append(" · ")
                    if (executingLine == null) {
                        append("Active line unknown")
                    } else {
                        append("Executing line $executingLine")
                        progress.executingLineChangedAt?.let {
                            val millis = java.time.Duration.between(it, now).toMillis().coerceAtLeast(0)
                            // Fixed millisecond precision avoids shifting the following status text
                            // when trailing fractional digits happen to be zero.
                            val seconds = "${millis / 1000}.${(millis % 1000).toString().padStart(3, '0')}"
                            append(" · ")
                            withStyle(SpanStyle(fontFeatureSettings = "tnum")) {
                                appendVolatileContent("~$seconds s")
                            }
                        }
                    }
                    progress.sent?.let { line ->
                        append(if (line == progress.acknowledged) " · Line $line accepted" else " · Line $line sent")
                    }
                }
                GCodeOperation.Phase.COMPLETED -> append("Completed")
                GCodeOperation.Phase.FAILED -> append("Line ${progress.failedLine} rejected (${progress.error})")
                GCodeOperation.Phase.INTERRUPTED -> {
                    append("Interrupted · completion unknown")
                    progress.uncertainWrite?.let { append(" · write uncertain at line $it") }
                    progress.error?.let { append(" · $it") }
                }
            }
        }
}

@Composable
private fun Workspace(
    parent: NavigationParent,
    editor: GCodeEditor,
    controller: ComposableController,
    tag: String,
    showKeypads: Boolean,
    filename: String?,
    decorations: GCodeLineDecorations,
    header: @Composable () -> Unit,
) {
    val letters = remember(editor) { KeyClusterState(Keymaps.code) }
    val numbers = remember(editor) { KeyClusterState(Keymaps.numPlus) }
    Surface(Modifier.fillMaxSize()) {
        BoxWithConstraints(Modifier.fillMaxSize().testTag("$tag-workspace")) {
            val droHeight = digitalReadoutHeight(maxHeight)
            val droWidth = digitalReadoutWidth(droHeight)
            val gridUnit = LocalGridUnit.current
            val editorMaxWidth = minOf(maxWidth * 0.4f, 600.dp)
            Row(Modifier.fillMaxSize().padding(horizontal = 12.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                Column(
                    Modifier.weight(1f).fillMaxHeight().wrapContentWidth(Alignment.Start).widthIn(max = editorMaxWidth),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    header()
                    editor.Render(
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                        decorations = decorations,
                        filename = filename,
                    )
                }
                Column(
                    Modifier.fillMaxHeight(),
                    horizontalAlignment = Alignment.End,
                    verticalArrangement = Arrangement.SpaceBetween,
                ) {
                    DigitalReadout(controller, Modifier.size(droWidth, droHeight).testTag("$tag-dro"), parent = parent)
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
