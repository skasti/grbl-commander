package no.grblcommander.desktop.ui.components.controls.mpg

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class MpgGestureTest {
    @Test fun `radial drift only produces ticks after establishing a direction`() {
        val g = gesture(50, 0)
        assertEquals(0, g.moveTo(p(60, 0)))
        assertEquals(0, g.moveTo(p(60, 3)))
        assertEquals(0, g.moveTo(p(60, 7)))
        assertEquals(2, g.moveTo(p(85, 7)))
        assertEquals(1, g.moveTo(p(89, 7)))
    }

    @Test fun `equal path lengths produce equal ticks at different radii and along irregular paths`() {
        fun sample(x: Int, points: List<WheelPoint>): Int {
            val g = gesture(x, -16)
            assertEquals(1, g.moveTo(p(x, 0)))
            return points.sumOf(g::moveTo)
        }
        assertEquals(3, sample(38, listOf(p(68, 0))))
        assertEquals(3, sample(88, listOf(p(98, 0), p(104, 8), p(114, 8))))
    }

    @Test fun `ambiguous motion keeps direction and only sustained reverse intent flips it`() {
        val g = gesture(60, 0)
        assertEquals(1, g.moveTo(p(60, 16)))
        assertEquals(0, g.moveTo(p(60, 11))) // Opposite tangential sample, not enough to reverse.
        assertEquals(1, g.moveTo(p(76, 14))) // Radial sample keeps clockwise and clears intent.
        assertEquals(0, g.moveTo(p(76, 7)))
        assertEquals(0, g.moveTo(p(76, 2))) // Reversal crosses threshold without replay.
        assertTrue(g.moveTo(p(76, -16)) < 0)
    }

    @Test fun `the same centre crossing counts its full length at different sampling rates`() {
        fun cross(points: List<WheelPoint>) {
            val g = gesture(60, -16)
            assertEquals(1, g.moveTo(p(60, 0)))

            val ticks = points.map(g::moveTo)
            assertEquals(12, ticks.sum())
            assertTrue(ticks.all { it >= 0 })
            assertEquals(1, g.moveTo(p(-70, 0))) // Fractional travel carries across the centre.
        }

        cross(listOf(p(-64, 0)))
        cross(listOf(p(24, 0), p(8, 0), p(0, 0), p(-8, 0), p(-24, 0), p(-64, 0)))
    }

    @Test fun `a radial centre crossing cannot establish a direction`() {
        val g = gesture(60, 0)
        assertEquals(0, g.moveTo(p(-60, 0)))
        assertEquals(0, g.moveTo(p(-80, 0)))
        assertEquals(-1, g.moveTo(p(-80, 17)))
    }

    @Test fun `a fresh gesture does not inherit initial direction or fractional travel`() {
        val g = gesture(60, 0)
        assertEquals(0, g.moveTo(p(60, 14)))
        val next = gesture(60, 14)
        assertEquals(0, next.moveTo(p(66, 15)))
        assertEquals(0, next.moveTo(p(66, 8)))
        assertEquals(-1, next.moveTo(p(66, -1)))
    }

    private fun gesture(x: Int, y: Int) = MpgGesture(p(x, y), distancePerTick = 10.0, directionGuardRadius = 12.0)
    private fun p(x: Int, y: Int) = WheelPoint(x.toDouble(), y.toDouble())
}
