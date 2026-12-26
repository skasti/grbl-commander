package no.grblcommander.desktop.ui.components.controls

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import no.grblcommander.desktop.ui.ComposableController
import no.grblcommander.desktop.ui.components.dialogs.WorkCoordinateDialog
import no.grblcommander.desktop.ui.layout.LocalGridUnit
import no.grblcommander.desktop.ui.layout.ShellColors
import no.grblcommander.desktop.ui.layout.softkeyFace
import no.grblcommander.desktop.ui.layout.standardKeyGapRatio
import no.grblcommander.desktop.ui.navigation.LocalScreenActive
import no.grblcommander.desktop.ui.navigation.NavigationParent
import no.grblcommander.desktop.ui.rememberCurrentTime
import no.grblcommander.machine.firmware.ReportedAxis
import no.grblcommander.machine.protocol.WorkCoordinateSystem
import java.math.BigDecimal
import java.math.RoundingMode

private val readoutPadding = 10.dp

/** Keep the WCS row and three axis rows visible with full frame padding. */
@Composable
internal fun digitalReadoutHeight(workspaceHeight: Dp): Dp {
    val key = LocalGridUnit.current
    val minimum = with(LocalDensity.current) {
        val gap = (key * standardKeyGapRatio).roundToPx()
        (4 * key.roundToPx() + 3 * gap + 2 * readoutPadding.roundToPx()).toDp()
    }
    return maxOf(workspaceHeight * .40f, minimum)
}

/** Keep all seven WCS keys visible. */
@Composable
internal fun digitalReadoutWidth(height: Dp): Dp {
    val rowWidth = minimumRowWidth(7) + readoutPadding * 2
    return maxOf(height * (4f / 3f), rowWidth)
}

@Composable
private fun minimumRowWidth(count: Int): Dp {
    val key = LocalGridUnit.current
    return with(LocalDensity.current) {
        val gap = (key * standardKeyGapRatio).roundToPx()
        (count * key.roundToPx() + (count - 1) * gap).toDp()
    }
}

private const val missingReading = "—"

@Composable
internal fun DigitalReadout(
    controller: ComposableController,
    modifier: Modifier = Modifier,
    inputEnabled: Boolean = true,
    parent: NavigationParent? = null,
) {
    controller.state.collectAsState(context = Dispatchers.Main).value
    val session = controller.sessionIdentity.collectAsState(context = Dispatchers.Main).value
    controller.activeOperation.collectAsState(context = Dispatchers.Main).value
    rememberCurrentTime()
    // Read the latest report and metadata for the same session. A newer poll must not close the menu.
    val snapshot = controller.state.value
    val firmware = controller.firmwareInfo.takeIf { controller.sessionIdentity.value == session }
    val state = snapshot.digitalReadoutState(
        firmware?.reportedAxes.orEmpty(), controller.statusIsFresh(), firmware?.supportedWCOs,
    )
    val system = snapshot.parserState.activeWorkCoordinateSystem
    val zeroEnabled = inputEnabled && controller.activeOperation.value == null && snapshot.canZeroAxis()
    key(session) {
        DigitalReadoutPanel(
            state, modifier,
            enabled = inputEnabled && session != null && controller.changeWCS.enabled,
            onSelect = { target -> if (session != null) controller.requestWCS(target, session) },
            onZero = if (zeroEnabled && session != null && system != null) {
                { axis -> zeroWorkAxis(controller, axis, system, session) }
            } else null,
            onEdit = if (zeroEnabled && session != null && system != null && parent != null) {
                { axis, displayed ->
                    val initial = requireNotNull(axis.work)
                    WorkCoordinateDialog(axis.label, system, displayed).open(parent) { value ->
                        if (value != null) editWorkCoordinate(
                            controller, axis.slot, system, session, snapshot.commandEpoch, initial, value,
                        )
                    }
                }
            } else null,
        )
    }
}

@Composable
internal fun DigitalReadoutPanel(
    state: DigitalReadoutState,
    modifier: Modifier = Modifier,
    enabled: Boolean = false,
    onSelect: ((WorkCoordinateSystem) -> Unit)? = null,
    onZero: ((ReportedAxis) -> Unit)? = null,
    onEdit: ((ReadoutAxis, String) -> Unit)? = null,
) {
    val shape = RoundedCornerShape(6.dp)
    Column(
        modifier.clip(shape).background(ShellColors.frame).border(1.dp, ShellColors.outline, shape),
    ) {
        ReadoutWarning(state.availability)
        val live = state.availability == ReadoutAvailability.Live
        ReadoutContent(state, enabled && live, onSelect, onZero.takeIf { live }, onEdit.takeIf { live })
    }
}

@Composable
private fun ReadoutWarning(availability: ReadoutAvailability) {
    val (label, background, foreground) = when (availability) {
        ReadoutAvailability.Stale -> Triple("STALE", Color(0xFFFFD740), Color.Black)
        ReadoutAvailability.Disconnected -> Triple("DISCONNECTED", Color(0xFFB71C1C), Color.White)
        ReadoutAvailability.Live, ReadoutAvailability.Unavailable -> return
    }
    Text(
        label,
        Modifier.fillMaxWidth().background(background)
            .semantics(mergeDescendants = true) {}
            .padding(vertical = 4.dp),
        color = foreground,
        style = MaterialTheme.typography.labelLarge,
        fontWeight = FontWeight.Bold,
        textAlign = TextAlign.Center,
    )
}

@Composable
private fun ReadoutContent(
    state: DigitalReadoutState,
    enabled: Boolean,
    onSelect: ((WorkCoordinateSystem) -> Unit)?,
    onZero: ((ReportedAxis) -> Unit)?,
    onEdit: ((ReadoutAxis, String) -> Unit)?,
) {
    val showReadings = state.availability == ReadoutAvailability.Live ||
        state.availability == ReadoutAvailability.Stale
    val workColor = if (state.availability == ReadoutAvailability.Live) ShellColors.text else ShellColors.muted
    val decimals = if (state.inchCoordinates) 4 else 3
    BoxWithConstraints(Modifier.padding(readoutPadding)) {
        val panelWidth = if (constraints.hasBoundedWidth) maxWidth else 0.dp
        val columns = if (panelWidth >= 450.dp) 2 else 1
        val spacious = panelWidth >= 600.dp
        val gap = LocalGridUnit.current * standardKeyGapRatio
        val workSize = when {
            spacious -> 28.sp
            state.inchCoordinates -> 18.sp
            else -> 20.sp
        }
        val machineSize = if (spacious) 18.sp else 13.sp
        Column(Modifier.fillMaxWidth()) {
            if (state.availableWorkCoordinateSystems.isNotEmpty()) {
                CoordinateSystems(
                    state.availableWorkCoordinateSystems,
                    state.activeWorkCoordinateSystem.takeIf { showReadings },
                    enabled, onSelect,
                )
                Spacer(Modifier.height(gap))
            }
            if (state.availability == ReadoutAvailability.Unavailable) {
                Text(
                    "Unavailable",
                    Modifier.padding(bottom = 4.dp),
                    color = ShellColors.muted,
                    style = MaterialTheme.typography.labelLarge,
                )
            }
            if (state.axes.isEmpty()) {
                Text(
                    "No axes available",
                    color = ShellColors.muted,
                    style = MaterialTheme.typography.bodyMedium,
                )
            } else {
                Column(
                    Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(gap),
                ) {
                    state.axes.chunked(columns).forEach { row ->
                        Row(Modifier.fillMaxWidth().height(LocalGridUnit.current)) {
                            row.forEachIndexed { index, axis ->
                                if (index > 0) {
                                    VerticalDivider(Modifier.fillMaxHeight(), color = ShellColors.outline)
                                }
                                AxisCoordinates(
                                    axis,
                                    work = formatReading(axis.work.takeIf { showReadings }, decimals),
                                    machine = "(${formatReading(axis.machine.takeIf { showReadings }, decimals)})",
                                    workColor, workSize, machineSize, decimals,
                                    Modifier.weight(1f).padding(
                                        start = if (index == 0) 0.dp else readoutPadding,
                                        end = if (columns == 2 && index == 0) readoutPadding else 0.dp,
                                    ),
                                    onZero, onEdit,
                                )
                            }
                            if (row.size < columns) {
                                VerticalDivider(Modifier.fillMaxHeight(), color = ShellColors.outline)
                                Spacer(Modifier.weight(1f))
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CoordinateSystems(
    systems: List<WorkCoordinateSystem>,
    activeSystem: String?,
    enabled: Boolean,
    onSelect: ((WorkCoordinateSystem) -> Unit)?,
) {
    val size = LocalGridUnit.current
    val (direct, extended) = systems.partition { it <= WorkCoordinateSystem.G59 }
    val menuEnabled = enabled && extended.any { it.code != activeSystem }
    val screenActive = LocalScreenActive.current
    var expanded by remember(screenActive, enabled, extended, activeSystem) { mutableStateOf(false) }

    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).widthIn(min = minimumRowWidth(direct.size + 1)),
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        direct.forEach { system ->
            val active = system.code == activeSystem
            CoordinateTile(system.code, active, enabled && !active, onSelect != null) {
                onSelect?.invoke(system)
            }
        }
        val active = extended.firstOrNull { it.code == activeSystem }
        Box {
            CoordinateTile(active?.code.orEmpty(), active != null, menuEnabled, onSelect != null, expanded) {
                expanded = !expanded
            }
            // The popup owns a separate input layer outside the screen stack.
            if (!screenActive || !menuEnabled) return@Box
            val menuWidth = 160.dp
            DropdownMenu(
                offset = DpOffset(size - menuWidth, 4.dp),
                modifier = Modifier.width(menuWidth),
                shape = RoundedCornerShape(6.dp),
                border = BorderStroke(1.dp, ShellColors.accent),
                expanded = expanded,
                onDismissRequest = { expanded = false },
                containerColor = ShellColors.header,
            ) {
                extended.forEach { system ->
                    val current = system == active
                    DropdownMenuItem(
                        contentPadding = PaddingValues(horizontal = size / 2),
                        text = { Text(system.code, fontSize = 20.sp, fontWeight = FontWeight.SemiBold) },
                        enabled = enabled && !current,
                        modifier = Modifier.heightIn(min = maxOf(size, 64.dp))
                            .semantics { selected = current },
                        onClick = {
                            expanded = false
                            onSelect?.invoke(system)
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun CoordinateTile(
    label: String,
    active: Boolean,
    enabled: Boolean,
    interactive: Boolean,
    expanded: Boolean? = null,
    clickLabel: String? = null,
    onClick: () -> Unit,
) {
    val size = LocalGridUnit.current
    val action = if (interactive) {
        Modifier.clickable(enabled = enabled, role = Role.Button, onClickLabel = clickLabel, onClick = onClick)
    } else Modifier
    Box(
        Modifier.size(size).softkeyFace(active || expanded == true).then(action).semantics(mergeDescendants = true) {
            if (clickLabel == null) selected = active
            if (expanded != null) {
                contentDescription = "Extended work coordinate systems"
                stateDescription = if (expanded) "Expanded" else "Collapsed"
            }
        },
        contentAlignment = Alignment.Center,
    ) {
        val color = if (active || enabled) ShellColors.text else ShellColors.muted
        Text(
            label, color = color,
            fontSize = (size.value * if (label.length > 3) .25f else .35f).sp,
            fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis,
        )
        if (expanded != null) {
            Text(
                if (expanded) "\u25B2" else "\u25BC",
                Modifier.align(if (active) Alignment.BottomCenter else Alignment.Center),
                color = if (enabled) ShellColors.text else ShellColors.muted,
                fontSize = (size.value * if (active) .20f else .32f).sp,
            )
        }
    }
}

@Composable
private fun AxisCoordinates(
    axis: ReadoutAxis,
    work: String,
    machine: String,
    workColor: Color,
    workSize: TextUnit,
    machineSize: TextUnit,
    decimals: Int,
    modifier: Modifier,
    onZero: ((ReportedAxis) -> Unit)?,
    onEdit: ((ReadoutAxis, String) -> Unit)?,
) {
    Row(
        modifier,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val supported = axis.slot.axis != null
        val enabled = supported && onZero != null && axis.work?.isFinite() == true
        CoordinateTile(axis.label, false, enabled, supported, clickLabel = "Zero ${axis.label}") {
            onZero?.invoke(axis.slot)
        }
        val sample = if (decimals == 4) "-000.0000" else "-000.000"
        val edit = if (enabled && onEdit != null) {
            Modifier.fillMaxHeight().clickable(role = Role.Button, onClickLabel = "Edit ${axis.label}") { onEdit(axis, work) }
        } else Modifier
        CoordinateText(work, sample, workColor, workSize, Modifier.weight(1.25f).then(edit), FontWeight.Medium)
        CoordinateText(machine, "($sample)", ShellColors.muted, machineSize, Modifier.weight(1f), FontWeight.Normal)
    }
}

@Composable
private fun CoordinateText(
    text: String,
    sample: String,
    color: Color,
    size: TextUnit,
    modifier: Modifier,
    weight: FontWeight,
) {
    BoxWithConstraints(modifier, contentAlignment = Alignment.CenterEnd) {
        val measurer = rememberTextMeasurer()
        val style = LocalTextStyle.current.copy(
            fontFamily = FontFamily.Monospace, fontWeight = weight, letterSpacing = 0.sp,
        )
        // Fit the signed format once per width, independent of the current position.
        val width = constraints.maxWidth
        val fontSize = remember(measurer, style, sample, width, size) {
            (size.value.toInt() downTo 1).firstOrNull { candidate ->
                measurer.measure(sample, style.copy(fontSize = candidate.sp), softWrap = false).size.width <= width
            }?.sp ?: size
        }
        Text(
            text, Modifier.fillMaxWidth(), color = color, style = style, fontSize = fontSize,
            textAlign = TextAlign.End, maxLines = 1, overflow = TextOverflow.Ellipsis,
        )
    }
}

private fun formatReading(value: Double?, decimals: Int): String =
    value?.takeIf { it.isFinite() }
        ?.let { BigDecimal.valueOf(it).setScale(decimals, RoundingMode.HALF_UP).toPlainString() }
        ?: missingReading
