package no.grblcommander.desktop.mode.manual

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.withContext
import no.grblcommander.desktop.ui.ComposableController
import no.grblcommander.desktop.ui.components.controls.DigitalReadout
import no.grblcommander.desktop.ui.components.controls.digitalReadoutHeight
import no.grblcommander.desktop.ui.components.controls.digitalReadoutWidth
import no.grblcommander.desktop.ui.components.controls.mpg.VirtualMpg
import no.grblcommander.desktop.ui.components.dialogs.ControllerActionFailure
import no.grblcommander.desktop.ui.layout.LocalGridUnit
import no.grblcommander.desktop.ui.layout.ShellColors
import no.grblcommander.desktop.ui.layout.softkeyFace
import no.grblcommander.desktop.ui.layout.standardKeyGapRatio
import no.grblcommander.desktop.ui.navigation.BottomSoftKeySlot
import no.grblcommander.desktop.ui.navigation.LocalScreenActive
import no.grblcommander.desktop.ui.navigation.Screen
import no.grblcommander.desktop.ui.rememberCurrentTime
import no.grblcommander.machine.session.JogRequest.Axis
import no.grblcommander.machine.session.MachineSnapshot.Connection

private val jogWords = Axis.entries.map { it.name }.toSet()
private val jogIncrements = listOf(
    0.001f, 0.002f, 0.005f,
    0.01f, 0.02f, 0.05f,
    0.1f, 0.2f, 0.5f,
    1f, 2f, 5f,
    10f,
)
private val shortcutIndices = jogIncrements.indices step 3

internal class MpgPulseLog(private val onPulse: () -> Unit = {}) {
    private var count = 0L
    private val history = mutableStateListOf<String>()
    val lines: List<String> get() = history

    fun record(ticks: Int) {
        val direction = if (ticks > 0) '>' else '<'
        repeat(abs(ticks)) {
            count++
            if (history.size == 500) history.removeAt(0)
            history.add(count.toString().padStart(4, '0') + " " + direction)
            onPulse()
        }
    }
}

@Composable
private fun MpgConsole(log: MpgPulseLog, modifier: Modifier) {
    Surface(modifier, shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceContainer) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("MPG debug", style = MaterialTheme.typography.titleMedium)
            LazyColumn(reverseLayout = true) {
                items(log.lines.size) { index ->
                    Text(log.lines[log.lines.lastIndex - index], fontFamily = FontFamily.Monospace)
                }
            }
        }
    }
}

@Composable
private fun JogKey(modifier: Modifier, enabled: Boolean, onClick: () -> Unit, content: @Composable (Color) -> Unit) {
    Box(
        modifier.softkeyFace(active = false).clickable(enabled = enabled, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        content(if (enabled) ShellColors.text else ShellColors.muted)
    }
}

@Composable
private fun IncrementButton(increase: Boolean, onClick: () -> Unit, enabled: Boolean, modifier: Modifier) {
    val unit = LocalGridUnit.current
    JogKey(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier.width(maxOf(64.dp, unit)).fillMaxHeight().semantics {
            contentDescription = if (increase) "Increase increment" else "Decrease increment"
        },
    ) { color ->
        Canvas(Modifier.size(28.dp)) {
            val horizontal = Offset(12.dp.toPx(), 0f)
            val vertical = Offset(0f, horizontal.x)
            drawLine(color, center - horizontal, center + horizontal, 4.dp.toPx(), StrokeCap.Round)
            if (increase) drawLine(color, center - vertical, center + vertical, 4.dp.toPx(), StrokeCap.Round)
        }
    }
}

@Composable
private fun JogNotification(message: String, onDismiss: () -> Unit) {
    val opacity = remember { Animatable(1f) }
    LaunchedEffect(Unit) {
        delay(10.seconds)
        opacity.animateTo(0f, tween())
        onDismiss()
    }
    Surface(
        modifier = Modifier.fillMaxWidth().alpha(opacity.value).semantics { liveRegion = LiveRegionMode.Polite },
        shape = MaterialTheme.shapes.medium,
        color = Color(0xF04B4B50),
        contentColor = Color.White,
    ) {
        Row(
            Modifier.clickable(onClickLabel = "Dismiss jog error", onClick = onDismiss)
                .heightIn(min = 44.dp).padding(horizontal = 8.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(message, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
            Text("×", style = MaterialTheme.typography.titleLarge)
        }
    }
}

@Composable
private fun JogButtons(
    modifier: Modifier,
    keyWidth: Dp,
    gap: Dp,
    axes: List<String>,
    extraAxes: List<Axis>,
    enabled: Boolean,
    stopEnabled: Boolean,
    onStop: () -> Unit,
    onStep: (Axis, Int) -> Unit,
) {
    val unit = LocalGridUnit.current
    val keyHeight = maxOf(52.dp, unit)
    val key = Modifier.size(keyWidth, keyHeight)
    @Composable
    fun direction(axis: Axis, sign: Int, arrow: String) {
        val label = axis.name + if (sign > 0) "+" else "−"
        JogKey(
            onClick = { onStep(axis, sign) },
            enabled = enabled && axis.name in axes,
            modifier = key.semantics { contentDescription = "Jog $label" },
        ) { color ->
            Text("$arrow $label", color = color, style = MaterialTheme.typography.titleMedium)
        }
    }

    val spacing = Arrangement.spacedBy(gap)
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(gap * 2), verticalAlignment = Alignment.CenterVertically) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = spacing) {
            direction(Axis.Y, 1, "↑")
            Row(horizontalArrangement = spacing) {
                direction(Axis.X, -1, "←")
                JogKey(
                    onClick = onStop,
                    enabled = stopEnabled,
                    modifier = key.semantics { contentDescription = "Stop jogging" },
                ) { color -> Text("Stop", color = color, style = MaterialTheme.typography.titleMedium) }
                direction(Axis.X, 1, "→")
            }
            direction(Axis.Y, -1, "↓")
        }
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = spacing) {
            val columns = listOf(Axis.Z) + extraAxes
            columns.forEach { axis ->
                Column(verticalArrangement = spacing) {
                    direction(axis, 1, "↑")
                    direction(axis, -1, "↓")
                }
            }
        }
    }
}

@Composable
private fun JogNotifications(
    errors: List<ControllerActionFailure>,
    onDismissError: (ControllerActionFailure) -> Unit,
    modifier: Modifier,
) {
    if (errors.isEmpty()) return
    val scroll = rememberScrollState()
    LaunchedEffect(errors.first()) { scroll.scrollTo(0) }
    // Compose offscreen notifications too so their timers keep running.
    Column(modifier.verticalScroll(scroll), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        errors.forEach { error ->
            key(error) {
                JogNotification(error.message) { onDismissError(error) }
            }
        }
    }
}

internal class ManualMode(
    private val controller: ComposableController,
    private val playAudio: suspend (MpgTickAudio) -> Unit = { it.play() },
) : Screen<Unit>(Unit) {
    override val bottomKeys = mapOf(
        BottomSoftKeySlot.F5 to controller.home.softKey(),
        BottomSoftKeySlot.F6 to controller.unlock.softKey(),
        BottomSoftKeySlot.F7 to controller.reset.softKey("🔄\nSoft Reset"),
    )

    private val jogging = controller.jogging
    private var mpgPulseSubmitted = false
    private var gestureCancellation by mutableIntStateOf(0)

    override fun onExclusiveInputCancelled() {
        endMpgGesture()
        gestureCancellation++
    }

    private fun submitMpgTicks(ticks: Int) {
        if (exclusivePointer == null) return
        mpgPulseSubmitted = true
        val direction = if (ticks > 0) 1 else -1
        repeat(abs(ticks)) { jogging.pulse(direction) }
    }

    private fun endMpgGesture() {
        exclusivePointer = null
        if (mpgPulseSubmitted) {
            mpgPulseSubmitted = false
            jogging.jogCancel()
        }
    }

    @Composable
    override fun Content() {
        val snapshot by controller.state.collectAsState(context = Dispatchers.Main)
        val session by controller.sessionIdentity.collectAsState(context = Dispatchers.Main)
        val jogErrors = remember { mutableStateListOf<ControllerActionFailure>() }
        LaunchedEffect(jogging) {
            withContext(Dispatchers.Main) {
                jogging.failure.filterNotNull().collect { failure ->
                    val notification = ControllerActionFailure("Jogging", failure)
                    if (jogErrors.firstOrNull()?.message == notification.message) {
                        // Replacing the keyed notification restarts its fade timer.
                        jogErrors[0] = notification
                    } else {
                        jogErrors.add(0, notification)
                    }
                }
            }
        }
        // Firmware metadata can arrive independently of a state update.
        rememberCurrentTime()
        val reportedAxes = controller.firmwareInfo.axes
        // Routine status reports can arrive before Compose collects them. Only a change
        // of session, connection or command epoch invalidates the axis metadata here.
        val latest = controller.state.value
        val axes = if (session != null && snapshot.connection == Connection.CONNECTED &&
            controller.sessionIdentity.value == session && latest.connection == Connection.CONNECTED &&
            latest.commandEpoch == snapshot.commandEpoch
        ) {
            reportedAxes.filter(jogWords::contains)
        } else {
            emptyList()
        }

        var requestedAxis by remember(session) { mutableStateOf<String?>(null) }
        val selectedAxis = requestedAxis?.takeIf(axes::contains) ?: axes.firstOrNull()
        val jogAvailable = selectedAxis != null && jogging.enabled
        val jogActive by jogging.jogging.collectAsState(context = Dispatchers.Main)
        // Do not carry a previous choice across a confirmed change in supported axes.
        LaunchedEffect(axes) {
            if (axes.isNotEmpty() && requestedAxis?.let { it !in axes } == true) requestedAxis = null
        }
        var incrementIndex by remember { mutableIntStateOf(0) }
        val increment = jogIncrements[incrementIndex]
        SideEffect {
            if (selectedAxis != null) {
                val axis = Axis.valueOf(selectedAxis)
                if (jogging.axis != axis) jogging.axis = axis
            }
            if (jogging.stepLength != increment) jogging.stepLength = increment
        }

        val tickAudio = remember(session) { MpgTickAudio() }
        val pulseLog = remember(tickAudio) { MpgPulseLog(tickAudio::pulse) }
        if (LocalScreenActive.current) {
            LaunchedEffect(tickAudio) { playAudio(tickAudio) }
            DisposableEffect(tickAudio) { onDispose { tickAudio.clear() } }
        }

        Surface(Modifier.fillMaxSize()) {
            BoxWithConstraints(Modifier.fillMaxSize().testTag("manual-workspace")) {
                val droHeight = digitalReadoutHeight(maxHeight)
                val droWidth = digitalReadoutWidth(droHeight)
                val horizontalInset = 12.dp
                val verticalInset = 8.dp
                val minimumWheelSize = 307.dp
                val belowReadout = maxHeight - verticalInset - droHeight
                val wheelMargin = ((belowReadout - minimumWheelSize) / 2).coerceIn(verticalInset, 60.dp)
                val wheelEnd = (wheelMargin - horizontalInset).coerceAtLeast(0.dp)
                val wheelSize = minOf(belowReadout - wheelMargin * 2, droWidth - wheelEnd)
                val extraAxes = axes.map(Axis::valueOf).filter { it != Axis.X && it != Axis.Y && it != Axis.Z }
                // Leave room for both fourth-axis buttons at both compact workspace heights.
                val keyWidth = maxOf(if (extraAxes.isEmpty()) 72.dp else 60.dp, LocalGridUnit.current)
                val gap = LocalGridUnit.current * standardKeyGapRatio
                // Match the individually rounded X−, Stop, X+ and Z keys and their gaps.
                val baseWidth = with(LocalDensity.current) {
                    (4 * keyWidth.roundToPx() + 2 * gap.roundToPx() + (gap * 2).roundToPx()).toDp()
                }
                // Keep XY and Stop fixed. Scroll the remaining pairs if the console runs out of space.
                val available = maxWidth - horizontalInset * 2 - droWidth - 32.dp - 72.dp
                val desiredWidth = with(LocalDensity.current) {
                    baseWidth + ((keyWidth.roundToPx() + gap.roundToPx()) * extraAxes.size).toDp()
                }
                val setupWidth = desiredWidth.coerceIn(baseWidth, maxOf(baseWidth, available))
                Row(
                    Modifier.fillMaxSize().padding(horizontal = horizontalInset, vertical = verticalInset),
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    Column(Modifier.width(setupWidth), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text("Jog setup", style = MaterialTheme.typography.titleLarge)
                        Text("Axis", style = MaterialTheme.typography.titleMedium)
                        if (axes.isEmpty()) {
                            Text("No confirmed axes", Modifier.heightIn(min = 48.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
                        } else {
                            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                axes.forEach { axis ->
                                    FilterChip(
                                        selected = selectedAxis == axis,
                                        onClick = { if (exclusivePointer == null) requestedAxis = axis },
                                        enabled = exclusivePointer == null,
                                        label = { Text(axis) },
                                        modifier = Modifier.heightIn(min = 48.dp).testTag("manual-axis-$axis"),
                                    )
                                }
                            }
                        }
                        Text("Increment (controller units)", style = MaterialTheme.typography.titleMedium)
                        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                shortcutIndices.forEach { index ->
                                    val step = jogIncrements[index]
                                    FilterChip(
                                        selected = increment == step,
                                        onClick = { if (exclusivePointer == null) incrementIndex = index },
                                        enabled = exclusivePointer == null,
                                        label = { Text(step.toString()) },
                                        modifier = Modifier.heightIn(min = 48.dp).testTag("manual-increment-$step"),
                                    )
                                }
                            }
                            Row(
                                modifier = Modifier.height(maxOf(48.dp, LocalGridUnit.current)),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                IncrementButton(
                                    increase = false,
                                    onClick = { if (exclusivePointer == null && incrementIndex > 0) incrementIndex-- },
                                    enabled = exclusivePointer == null && incrementIndex > 0,
                                    modifier = Modifier.testTag("manual-increment-minus"),
                                )
                                BasicTextField(
                                    value = increment.toString(),
                                    onValueChange = {},
                                    readOnly = true,
                                    singleLine = true,
                                    enabled = exclusivePointer == null,
                                    textStyle = MaterialTheme.typography.titleLarge.copy(
                                        textAlign = TextAlign.Center,
                                        color = if (exclusivePointer == null) ShellColors.text else ShellColors.muted,
                                    ),
                                    modifier = Modifier.weight(1f).width(120.dp).fillMaxHeight()
                                        .border(1.dp, MaterialTheme.colorScheme.outline, MaterialTheme.shapes.extraSmall)
                                        .testTag("manual-increment-value"),
                                    decorationBox = { field ->
                                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { field() }
                                    },
                                )
                                IncrementButton(
                                    increase = true,
                                    onClick = {
                                        if (exclusivePointer == null && incrementIndex < jogIncrements.lastIndex) incrementIndex++
                                    },
                                    enabled = exclusivePointer == null && incrementIndex < jogIncrements.lastIndex,
                                    modifier = Modifier.testTag("manual-increment-plus"),
                                )
                            }
                        }
                        JogButtons(
                            modifier = Modifier.weight(1f),
                            keyWidth = keyWidth,
                            gap = gap,
                            axes = axes,
                            extraAxes = extraAxes,
                            enabled = jogAvailable && exclusivePointer == null,
                            stopEnabled = jogActive && exclusivePointer == null,
                            onStop = {
                                if (exclusivePointer == null && session == controller.sessionIdentity.value && jogging.jogging.value) {
                                    jogging.jogCancel()
                                }
                            },
                        ) { axis, sign ->
                            if (exclusivePointer == null && jogging.enabled && session == controller.sessionIdentity.value &&
                                snapshot.commandEpoch == controller.state.value.commandEpoch &&
                                axis.name in controller.firmwareInfo.axes
                            ) {
                                requestedAxis = axis.name
                                jogging.axis = axis
                                jogging.step(length = sign * increment, axis = axis)
                            }
                        }
                        if (!jogAvailable) {
                            Text("Jogging is not available", color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    MpgConsole(
                        pulseLog,
                        Modifier.weight(1f).align(Alignment.Bottom).wrapContentWidth(Alignment.End)
                            .padding(bottom = wheelMargin - verticalInset)
                            .size(156.dp, wheelSize)
                            .testTag("manual-mpg-console"),
                    )
                    Column(
                        Modifier.fillMaxHeight(),
                        horizontalAlignment = Alignment.End,
                        verticalArrangement = Arrangement.SpaceBetween,
                    ) {
                        DigitalReadout(
                            controller,
                            Modifier.size(droWidth, droHeight).testTag("manual-dro"),
                            inputEnabled = exclusivePointer == null,
                            parent = this@ManualMode,
                        )
                        // A session or supported-axis change ends the current wheel gesture.
                        key(session, selectedAxis, snapshot.commandEpoch, gestureCancellation) {
                            VirtualMpg(
                                onTicks = { ticks ->
                                    if (session == controller.sessionIdentity.value &&
                                        snapshot.commandEpoch == controller.state.value.commandEpoch &&
                                        selectedAxis != null && selectedAxis in controller.firmwareInfo.axes
                                    ) {
                                        pulseLog.record(ticks)
                                        submitMpgTicks(ticks)
                                    }
                                },
                                modifier = Modifier.padding(end = wheelEnd, bottom = wheelMargin - verticalInset)
                                    .size(wheelSize).testTag("manual-mpg"),
                                enabled = jogAvailable,
                                onGestureOwnerChanged = { pointer ->
                                    if (pointer == null) {
                                        endMpgGesture()
                                    } else if (selectedAxis != null) {
                                        exclusivePointer = pointer
                                    }
                                },
                            )
                        }
                    }
                }
                JogNotifications(
                    errors = jogErrors,
                    onDismissError = { jogErrors.remove(it) },
                    modifier = Modifier.align(Alignment.TopStart)
                        .padding(horizontal = horizontalInset, vertical = verticalInset)
                        .width(setupWidth).heightIn(max = 200.dp),
                )
            }
        }
    }
}
