package no.grblcommander.desktop.ui.components.controls

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.math.BigDecimal
import java.math.RoundingMode
import kotlinx.coroutines.Dispatchers
import no.grblcommander.core.controller.Controller
import no.grblcommander.desktop.ui.layout.LocalGridUnit
import no.grblcommander.desktop.ui.layout.ShellColors
import no.grblcommander.desktop.ui.layout.softkeyFace
import no.grblcommander.desktop.ui.rememberCurrentTime

private const val missingReading = "—"

@Composable
fun DigitalReadout(controller: Controller, modifier: Modifier = Modifier) {
    val snapshot by controller.state.collectAsState(context = Dispatchers.Main)
    // Recheck freshness and late firmware metadata even when status reports stop.
    rememberCurrentTime()
    val axes = controller.firmwareInfo.axes
    // A replacement session may already be ahead of the collected snapshot.
    val state = snapshot.digitalReadoutState(
        axes.takeIf { controller.state.value === snapshot }.orEmpty(),
        controller.statusIsFresh(),
    )
    DigitalReadoutPanel(state, modifier)
}

@Composable
internal fun DigitalReadoutPanel(state: DigitalReadoutState, modifier: Modifier = Modifier) {
    val shape = RoundedCornerShape(6.dp)
    Column(
        modifier.clip(shape).background(ShellColors.frame).border(1.dp, ShellColors.outline, shape),
    ) {
        ReadoutWarning(state.availability)
        ReadoutContent(state)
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
private fun ReadoutContent(state: DigitalReadoutState) {
    val showReadings = state.availability == ReadoutAvailability.Live ||
        state.availability == ReadoutAvailability.Stale
    val workColor = if (state.availability == ReadoutAvailability.Live) ShellColors.text else ShellColors.muted
    val decimals = if (state.inchCoordinates) 4 else 3
    BoxWithConstraints(Modifier.padding(horizontal = 10.dp, vertical = 8.dp)) {
        val panelWidth = if (constraints.hasBoundedWidth) maxWidth else 0.dp
        val columns = if (panelWidth >= 450.dp) 2 else 1
        val spacious = panelWidth >= 600.dp
        val rowHeight = if (spacious) 54.dp else 43.dp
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
                    panelWidth,
                )
                Spacer(Modifier.height(8.dp))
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
                Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
                    state.axes.chunked(columns).forEach { row ->
                        HorizontalDivider(color = ShellColors.outline)
                        Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min)) {
                            row.forEachIndexed { index, axis ->
                                if (index > 0) {
                                    VerticalDivider(Modifier.fillMaxHeight(), color = ShellColors.outline)
                                }
                                AxisCoordinates(
                                    axis,
                                    work = formatReading(axis.work.takeIf { showReadings }, decimals),
                                    machine = "(${formatReading(axis.machine.takeIf { showReadings }, decimals)})",
                                    workColor, workSize, machineSize,
                                    Modifier.weight(1f).heightIn(min = rowHeight),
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
private fun CoordinateSystems(systems: List<String>, activeSystem: String?, width: Dp) {
    val size = LocalGridUnit.current
    val gap = ((width - size * systems.size) / (systems.size - 1).coerceAtLeast(1))
        .coerceIn(2.dp, size * .8f)
    Row(
        Modifier.horizontalScroll(rememberScrollState()).widthIn(min = width),
        horizontalArrangement = Arrangement.spacedBy(gap, Alignment.CenterHorizontally),
    ) {
        systems.forEach { system ->
            val active = system == activeSystem
            Box(
                Modifier.size(size)
                    .softkeyFace(active)
                    .semantics(mergeDescendants = true) { selected = active },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    system,
                    color = if (active) ShellColors.text else ShellColors.muted,
                    fontSize = (size.value * .35f).sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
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
    modifier: Modifier,
) {
    Row(
        modifier.padding(horizontal = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier.defaultMinSize(minWidth = 27.dp, minHeight = 27.dp)
                .background(ShellColors.key, RoundedCornerShape(4.dp))
                .padding(horizontal = 4.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(axis.label, color = ShellColors.text, fontSize = 16.sp, fontWeight = FontWeight.Bold)
        }
        CoordinateText(work, workColor, workSize, Modifier.weight(1.25f), FontWeight.Medium)
        CoordinateText(machine, ShellColors.muted, machineSize, Modifier.weight(1f), FontWeight.Normal)
    }
}

@Composable
private fun CoordinateText(text: String, color: Color, size: TextUnit, modifier: Modifier, weight: FontWeight) {
    Text(
        text,
        modifier,
        color = color,
        fontFamily = FontFamily.Monospace,
        fontWeight = weight,
        fontSize = size,
        letterSpacing = 0.sp,
        textAlign = TextAlign.End,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}

private fun formatReading(value: Double?, decimals: Int): String =
    value?.takeIf { it.isFinite() }
        ?.let { BigDecimal.valueOf(it).setScale(decimals, RoundingMode.HALF_UP).toPlainString() }
        ?: missingReading
