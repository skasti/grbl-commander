package no.grblcommander.core.controller

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class PulseWindowTest {
    @Test fun `mean interval includes equality and excludes arrivals older than one second`() {
        val window = PulseWindow()
        val interval = 100.milliseconds
        assertFalse(window.record(0.seconds, interval))
        assertFalse(window.record(150.milliseconds, interval))
        assertTrue(window.record(200.milliseconds, interval))
        assertFalse(window.record(1201.milliseconds, interval))
        window.clear()
        assertFalse(window.record(1210.milliseconds, interval))
    }

    @Test fun `timeout uses twice the nominal interval within the MPG limits`() {
        assertEquals(50.milliseconds, PulseWindow.timeout(PulseWindow.interval(0.1f, 600f)))
        assertEquals(100.milliseconds, PulseWindow.timeout(PulseWindow.interval(1f, 1200f)))
        assertEquals(200.milliseconds, PulseWindow.timeout(PulseWindow.interval(10f, 600f)))
    }
}
