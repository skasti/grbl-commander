package no.grblcommander.desktop.ui.components.controls.mpg

import androidx.compose.ui.geometry.Offset
import kotlin.math.hypot

/** Positions in dp relative to the wheel centre, with positive Y down. */
internal data class MpgTracePoint(val elapsedMillis: Long, val position: Offset)

internal data class MpgTrace(val points: List<MpgTracePoint>) {
    init {
        require(points.firstOrNull()?.elapsedMillis == 0L) { "A trace must start at 0 ms" }
        require(points.all { it.position.x.isFinite() && it.position.y.isFinite() }) { "Non-finite coordinate" }
        require(points.zipWithNext().all { (from, to) -> from.elapsedMillis <= to.elapsedMillis }) {
            "Trace timestamps must be in nondecreasing order"
        }
    }

    val lengthDp: Double get() = points.zipWithNext().sumOf { (from, to) ->
        hypot((to.position.x - from.position.x).toDouble(), (to.position.y - from.position.y).toDouble())
    }

    /** Retain all original corners and interpolate linearly between them, including during holds. */
    fun sampled(stepMillis: Long): List<MpgTracePoint> {
        require(stepMillis > 0)
        return buildList {
            add(points.first())
            for ((from, to) in points.zipWithNext()) {
                val duration = to.elapsedMillis - from.elapsedMillis
                var offset = stepMillis
                while (offset < duration) {
                    val fraction = offset.toFloat() / duration
                    add(MpgTracePoint(from.elapsedMillis + offset, from.position + (to.position - from.position) * fraction))
                    if (duration - offset <= stepMillis) break
                    offset += stepMillis
                }
                add(to)
            }
        }
    }
}
