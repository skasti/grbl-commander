package no.grblcommander.desktop.ui.components.controls.mpg

import androidx.compose.ui.geometry.Offset
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE

private const val HEADER = "elapsed_ms,x_dp,y_dp"

internal fun MpgTrace.writeTo(path: Path) {
    Files.writeString(path, toCsv(), CREATE_NEW, WRITE)
}

internal fun MpgTrace.toCsv(): String = buildString {
    appendLine(HEADER)
    for ((elapsedMillis, position) in points) {
        appendLine("$elapsedMillis,${position.x},${position.y}")
    }
}

internal fun parseMpgTrace(csv: String): MpgTrace {
    val lines = csv.lineSequence().filter { it.isNotBlank() }.iterator()
    require(lines.hasNext() && lines.next() == HEADER) { "Expected $HEADER" }
    return MpgTrace(buildList {
        for ((index, line) in lines.asSequence().withIndex()) {
            val fields = line.split(',')
            require(fields.size == 3) { "Expected three fields on data row ${index + 1}" }
            add(MpgTracePoint(fields[0].toLong(), Offset(fields[1].toFloat(), fields[2].toFloat())))
        }
    })
}
