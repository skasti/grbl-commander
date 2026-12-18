package no.grblcommander.desktop.ui.components.controls.mpg

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.runComposeUiTest
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class MpgTraceReplayTest {
    @Test fun `held mouse emits seven ticks at eight millisecond sampling`() = verify(MpgReplayInput.Mouse, 8, 1)
    @Test fun `held mouse emits seven reverse ticks at slower sampling`() = verify(MpgReplayInput.Mouse, 16, -1)
    @Test fun `simulated touch follows the same path and tick schedule`() = verify(MpgReplayInput.Touch, 16, 1)

    private fun verify(input: MpgReplayInput, stepMillis: Long, sign: Int) = runComposeUiTest {
        val trace = referenceTrace(sign)
        assertEquals(96.0, trace.lengthDp)
        val probe = MpgTraceProbe()
        setContent {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                VirtualMpg(probe::onTicks, probe.observe(Modifier.testTag("trace-mpg")), onGestureActiveChanged = probe::onGestureActiveChanged)
            }
        }
        onNodeWithTag("trace-mpg").replayMpgTrace(trace, input, stepMillis)
        runOnIdle {
            assertFalse(probe.active)
            // 6 dp to acquire intent, then one tick per 12 dp. First leg is 0.2 dp/ms;
            // second leg is 0.3 dp/ms after an 80 ms hold. Allow one sample plus 2 ms
            // for the oblique intent projection and integer sample timestamps.
            val expectedTimes = listOf(90L, 220L, 260L, 300L, 340L, 380L, 420L)
            val pulses = probe.ticks.flatMap { event -> List(abs(event.ticks)) { event.elapsedMillis to event.ticks.compareTo(0) } }
            assertEquals(List(7) { sign }, pulses.map { it.second })
            expectedTimes.zip(pulses).forEachIndexed { index, (expected, actual) ->
                assertTrue(abs(actual.first - expected) <= stepMillis + 2, "Tick ${index + 1}: expected ~$expected ms, got ${actual.first} ms")
            }
            assertTrue(probe.ticks.none { it.elapsedMillis in 120..200 }, "A stationary hold emitted ticks")
        }
    }
}

internal fun referenceTrace(sign: Int = 1) = MpgTrace(
    listOf(
        MpgTracePoint(0, Offset(80f, 0f)),
        MpgTracePoint(120, Offset(80f, 24f * sign)),
        MpgTracePoint(200, Offset(80f, 24f * sign)),
        MpgTracePoint(440, Offset(152f, 24f * sign)),
    ),
)
