package no.grblcommander.desktop.ui.components.controls.mpg

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlin.math.abs

internal data class MpgTracePanel(val title: String, val detail: String, val probe: MpgTraceProbe = MpgTraceProbe())

/** A diagnostic view of the actual probes used in the assertions, not a second replay. */
@Composable
internal fun MpgTraceGallery(panels: List<MpgTracePanel>) {
    MaterialTheme(colorScheme = darkColorScheme()) {
        Surface(Modifier.fillMaxSize()) {
            Column(
                modifier = Modifier.fillMaxSize().padding(36.dp),
                verticalArrangement = Arrangement.spacedBy(20.dp),
            ) {
                Text("Virtual MPG · Replay checks", style = MaterialTheme.typography.headlineMedium)
                Text("No controller connected. Tick times are measured on the simulated input clock.")
                Text(
                    "Cyan: path · Green: start · Amber: tick event. The time strip runs left to right; " +
                        "bars below the line are negative ticks.",
                )
                val columns = 4
                for (row in panels.chunked(columns)) {
                    Row(Modifier.fillMaxWidth().weight(1f), horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                        for (panel in row) {
                            TraceCard(panel, Modifier.weight(1f))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TraceCard(panel: MpgTracePanel, modifier: Modifier) {
    val probe = panel.probe
    val points = probe.points
    val ticks = probe.ticks
    val durationMillis = points.lastOrNull()?.elapsedMillis ?: 0
    Surface(
        modifier = modifier.fillMaxSize(),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainer,
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterVertically),
        ) {
            Text(panel.title, style = MaterialTheme.typography.titleLarge)
            Text(panel.detail, style = MaterialTheme.typography.bodyMedium)
            VirtualMpg(
                onTicks = probe::onTicks,
                modifier = probe.observe(Modifier.testTag(panel.title)).traceOverlay(probe),
                onGestureOwnerChanged = { probe.onGestureActiveChanged(it != null) },
            )
            val positive = ticks.sumOf { it.ticks.coerceAtLeast(0) }
            val negative = ticks.sumOf { it.ticks.coerceAtMost(0) }
            val signedTicks = listOf(positive, negative).filter { it != 0 }
                .joinToString(" / ") { it.signed() }.ifEmpty { "0" }
            Text("$signedTicks ticks · $durationMillis ms", style = MaterialTheme.typography.titleMedium)
            TickReadout(ticks, durationMillis)

        }
    }
}

@Composable
private fun TickReadout(ticks: List<MpgTickEvent>, durationMillis: Long) {
    // A fixed height keeps the wheel still even when a growing tick list switches to a time strip.
    Box(Modifier.fillMaxWidth().height(36.dp), contentAlignment = Alignment.Center) {
        if (ticks.size > 8) {
            val baseline = MaterialTheme.colorScheme.outline
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    "First tick: ${ticks.first().elapsedMillis} ms · Last tick: ${ticks.last().elapsedMillis} ms",
                    style = MaterialTheme.typography.bodySmall,
                )
                Canvas(Modifier.fillMaxWidth(0.88f).height(14.dp)) {
                    drawLine(baseline, Offset(0f, center.y), Offset(size.width, center.y))
                    for (event in ticks) {
                        val x = (event.elapsedMillis.toFloat() / durationMillis.coerceAtLeast(1)) * size.width
                        val extent = (3.dp.toPx() + abs(event.ticks).toFloat()).coerceAtMost(center.y - 1f)
                        val tip = center.y - if (event.ticks > 0) extent else -extent
                        drawLine(Color(0xFFFFC46B), Offset(x, center.y), Offset(x, tip), strokeWidth = 2.dp.toPx())
                    }
                }
            }
        } else {
            val log = if (ticks.isEmpty()) "No tick events" else {
                "Tick events: " + ticks.joinToString("  ·  ") { "${it.ticks.signed()}\u00a0@\u00a0${it.elapsedMillis}" }
            }
            Text(log, style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center, maxLines = 2)
        }
    }
}

private fun Int.signed(): String = if (this > 0) "+$this" else toString()
