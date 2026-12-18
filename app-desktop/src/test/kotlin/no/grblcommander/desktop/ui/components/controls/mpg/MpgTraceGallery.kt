package no.grblcommander.desktop.ui.components.controls.mpg

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp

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
                val columns = 3
                for (row in panels.chunked(columns)) {
                    Row(Modifier.fillMaxWidth().weight(1f), horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                        for (panel in row) {
                            TraceCard(panel, Modifier.weight(1f))
                        }
                        if (row.size < columns) {
                            Surface(
                                modifier = Modifier.weight((columns - row.size).toFloat()).fillMaxSize(),
                                shape = MaterialTheme.shapes.large,
                                color = MaterialTheme.colorScheme.surfaceContainer,
                            ) {
                                Column(
                                    modifier = Modifier.padding(28.dp),
                                    verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
                                ) {
                                    Text("Reading the traces", style = MaterialTheme.typography.titleLarge)
                                    Text("Cyan: cursor path · Green: start · Amber: tick event")
                                    Text(
                                        "One event can contain several ticks. For example, +6 @ 440 means " +
                                            "six ticks arrived at the 440 ms input timestamp.",
                                    )
                                }
                            }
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
    val eventLog = ticks.joinToString("  ·  ") { "${it.ticks.signed()}\u00a0@\u00a0${it.elapsedMillis}" }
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
                onGestureActiveChanged = probe::onGestureActiveChanged,
            )
            val positive = ticks.sumOf { it.ticks.coerceAtLeast(0) }
            val negative = ticks.sumOf { it.ticks.coerceAtMost(0) }
            val signedTicks = listOf(positive, negative).filter { it != 0 }
                .joinToString(" / ") { it.signed() }.ifEmpty { "0" }
            Text("$signedTicks ticks · ${points.lastOrNull()?.elapsedMillis ?: 0} ms", style = MaterialTheme.typography.titleMedium)
            Text(
                text = if (eventLog.isEmpty()) "No tick events" else "Tick events (ms): $eventLog",
                style = MaterialTheme.typography.bodySmall,
                textAlign = TextAlign.Center,
                // Do not move the wheel when the tick log wraps during a held drag.
                minLines = 2,
                maxLines = 2,
            )
        }
    }
}

private fun Int.signed(): String = if (this > 0) "+$this" else toString()
