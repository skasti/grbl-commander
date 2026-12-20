package no.grblcommander.desktop.ui.components.controls.mpg

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import java.awt.FileDialog
import java.io.IOException
import java.nio.file.Path as FilePath
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Launch from the desktop test sources to try real touch or mouse input without a controller. */
fun main() = application {
    Window(
        onCloseRequest = ::exitApplication,
        title = "Virtual MPG · Test fixture",
        state = rememberWindowState(width = 680.dp, height = 560.dp),
    ) {
        MpgFixture { trace ->
            val dialog = FileDialog(window, "Save MPG trace", FileDialog.SAVE)
            val destination = try {
                dialog.file = "mpg-trace.csv"
                dialog.isVisible = true
                dialog.file?.let { FilePath.of(dialog.directory, it) }
            } finally {
                dialog.dispose()
            }
            destination?.let {
                withContext(Dispatchers.IO) { trace.writeTo(it) }
                it.fileName.toString()
            }
        }
    }
}

@Composable
internal fun MpgFixture(saveTrace: suspend (MpgTrace) -> String? = { null }) {
    val probe = remember { MpgTraceProbe() }
    val scope = rememberCoroutineScope()
    var count by remember { mutableIntStateOf(0) }
    var last by remember { mutableIntStateOf(0) }
    var saving by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("") }
    val trace = if (probe.active) null else probe.points.takeIf { it.isNotEmpty() }?.let(::MpgTrace)
    val direction = when {
        last > 0 -> "clockwise"
        last < 0 -> "counter-clockwise"
        else -> "stationary"
    }
    val signedCount = if (count > 0) "+$count" else count.toString()

    MaterialTheme(colorScheme = darkColorScheme()) {
        Surface(Modifier.fillMaxSize()) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
            ) {
                Text("No controller connected")
                Text("Drag with touch or the primary mouse button")
                VirtualMpg(
                    onTicks = { ticks ->
                        count += ticks
                        last = ticks
                        probe.onTicks(ticks)
                    },
                    modifier = probe.observe(Modifier.testTag("fixture-mpg")).traceOverlay(probe),
                    onGestureOwnerChanged = { pointer ->
                        val active = pointer != null
                        if (active) {
                            count = 0
                            last = 0
                            status = ""
                        }
                        probe.onGestureActiveChanged(active)
                    },
                )
                Text("Ticks: $signedCount · $direction")
                Text(
                    when {
                        probe.active -> "Recording…"
                        trace != null -> String.format(
                            Locale.ROOT, "Path: %.1f dp · %d ms", trace.lengthDp, trace.points.last().elapsedMillis,
                        )
                        else -> "No path recorded"
                    },
                )
                Button(
                    enabled = trace != null && !saving,
                    onClick = {
                        val recording = trace ?: return@Button
                        saving = true
                        scope.launch {
                            try {
                                saveTrace(recording)?.let { status = "Saved $it" }
                            } catch (error: IOException) {
                                status = "Could not save: ${error.localizedMessage}"
                            } finally {
                                saving = false
                            }
                        }
                    },
                ) {
                    Text("Save trace…")
                }
                Text(status.ifEmpty { "Cyan: path · Amber: tick events · Green: start" })
            }
        }
    }
}

internal fun Modifier.traceOverlay(probe: MpgTraceProbe) = drawWithContent {
    drawContent()
    val points = probe.points
    if (points.isEmpty()) return@drawWithContent
    val scale = density
    val start = center + points.first().position * scale
    val path = Path().apply {
        moveTo(start.x, start.y)
        for (point in points.drop(1)) {
            val projected = center + point.position * scale
            lineTo(projected.x, projected.y)
        }
    }
    drawPath(path, Color(0xFF67E8F9), style = Stroke(width = 2.dp.toPx()))
    for (event in probe.ticks) {
        drawCircle(Color(0xFFFFC46B), radius = 3.dp.toPx(), center = center + event.position * scale)
    }
    drawCircle(Color(0xFF8DFFA4), radius = 4.dp.toPx(), center = start)
}
