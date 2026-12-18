package no.grblcommander.desktop.ui.components.controls.mpg

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.sign

/** Points are relative to the wheel centre in screen coordinates (positive Y down). */
internal data class WheelPoint(val x: Double, val y: Double)

/**
 * One pointer gesture. Tangential travel establishes direction; total segment length produces ticks.
 * Direction acquisition and reversal deliberately do not replay travel from earlier samples.
 */
internal class MpgGesture(
    start: WheelPoint,
    private val distancePerTick: Double,
    private val directionGuardRadius: Double,
) {
    private var previous = start
    private var direction = 0
    private var candidate = 0
    private var intentDistance = 0.0
    private var remainder = 0.0

    fun moveTo(point: WheelPoint): Int {
        val from = previous
        previous = point
        val dx = point.x - from.x
        val dy = point.y - from.y
        val distance = hypot(dx, dy)
        if (distance == 0.0) return 0

        // Use closest approach so a sparse sample cannot skip the direction guard.
        // Crossing the guard is ambiguous for direction, but its distance still counts.
        val closest = (-(from.x * dx + from.y * dy) / (distance * distance)).coerceIn(0.0, 1.0)
        val tangential = if (hypot(from.x + closest * dx, from.y + closest * dy) <= directionGuardRadius) {
            0.0
        } else {
            val centreX = (from.x + point.x) / 2
            val centreY = (from.y + point.y) / 2
            (centreX * dy - centreY * dx) / hypot(centreX, centreY)
        }
        val intent = tangential.sign.toInt()
        val directional = abs(tangential) >= distance * DIRECTIONAL_SHARE

        if (direction == 0 || (directional && intent == -direction)) {
            if (!directional) {
                clearIntent()
                return 0
            }
            if (candidate != intent) {
                candidate = intent
                intentDistance = 0.0
            }

            val threshold = distancePerTick * if (direction == 0) ACQUIRE_TICKS else REVERSE_TICKS
            val missing = threshold - intentDistance
            intentDistance += abs(tangential)
            if (intentDistance < threshold) return 0

            direction = intent
            clearIntent()
            remainder = 0.0
            // Only the part of this sample after direction becomes clear produces travel.
            return travel(distance * (1.0 - missing / abs(tangential)))
        }

        clearIntent()
        return travel(distance)
    }

    private fun clearIntent() {
        candidate = 0
        intentDistance = 0.0
    }

    private fun travel(distance: Double): Int {
        val accumulated = remainder + distance
        val ticks = (accumulated / distancePerTick).toInt()
        remainder = accumulated - ticks * distancePerTick
        return direction * ticks
    }

    private companion object {
        const val DIRECTIONAL_SHARE = 0.35
        const val ACQUIRE_TICKS = 0.5
        const val REVERSE_TICKS = 1.0
    }
}
