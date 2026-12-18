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
    @Test fun `held mouse emits seven ticks at eight millisecond sampling`() = verifyReference(MpgReplayInput.Mouse, 8, 1)
    @Test fun `held mouse emits seven reverse ticks at slower sampling`() = verifyReference(MpgReplayInput.Mouse, 16, -1)
    @Test fun `simulated touch follows the same path and tick schedule`() = verifyReference(MpgReplayInput.Touch, 16, 1)

    @Test fun `sustained reversal changes sign without replaying the reversal threshold`() {
        val trace = MpgTrace(
            listOf(
                MpgTracePoint(0, Offset(80f, 0f)),
                MpgTracePoint(200, Offset(80f, 40f)),
                MpgTracePoint(460, Offset(80f, -12f)),
            ),
        )
        assertEquals(92.0, trace.lengthDp)
        // Both legs are 0.2 dp/ms. At reversal, the tangent projects about 92%
        // of the vertical travel, so 12 dp of reverse intent takes ~13 dp (~65 ms).
        // Each subsequent 12 dp tick takes another 60 ms.
        val expected = listOf(90L to 1, 150L to 1, 325L to -1, 385L to -1, 445L to -1)
        assertPulses(expected, capture(trace, MpgReplayInput.Mouse, stepMillis = 8), toleranceMillis = 10)
    }

    @Test fun `coarse recording emits a batch at the original input timestamp`() {
        val actual = capture(referenceTrace(), MpgReplayInput.Mouse, stepMillis = null)
        assertEquals(listOf(120L to 1, 440L to 6), actual.map { it.elapsedMillis to it.ticks })
    }

    private fun verifyReference(input: MpgReplayInput, stepMillis: Long, sign: Int) {
        val trace = referenceTrace(sign)
        assertEquals(96.0, trace.lengthDp)
        // 6 dp to acquire intent, then one tick per 12 dp. First leg is 0.2 dp/ms;
        // second leg is 0.3 dp/ms after an 80 ms hold. Allow one sample plus 2 ms
        // for the oblique intent projection and integer sample timestamps.
        val expected = listOf(90L, 220L, 260L, 300L, 340L, 380L, 420L).map { it to sign }
        val actual = capture(trace, input, stepMillis)
        assertPulses(expected, actual, toleranceMillis = stepMillis + 2)
        assertTrue(actual.none { it.elapsedMillis in 120..200 }, "A stationary hold emitted ticks")
    }

    private fun capture(trace: MpgTrace, input: MpgReplayInput, stepMillis: Long?): List<MpgTickEvent> {
        val probe = MpgTraceProbe()
        runComposeUiTest {
            setContent {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    VirtualMpg(
                        onTicks = probe::onTicks,
                        modifier = probe.observe(Modifier.testTag("trace-mpg")),
                        onGestureActiveChanged = probe::onGestureActiveChanged,
                    )
                }
            }
            onNodeWithTag("trace-mpg").replayMpgTrace(trace, input, stepMillis)
            runOnIdle { assertFalse(probe.active) }
        }
        return probe.ticks
    }

    private fun assertPulses(expected: List<Pair<Long, Int>>, actual: List<MpgTickEvent>, toleranceMillis: Long) {
        val pulses = actual.flatMap { event ->
            List(abs(event.ticks)) { event.elapsedMillis to event.ticks.compareTo(0) }
        }
        assertEquals(expected.map { it.second }, pulses.map { it.second })
        expected.zip(pulses).forEachIndexed { index, (wanted, got) ->
            assertTrue(
                abs(got.first - wanted.first) <= toleranceMillis,
                "Tick ${index + 1}: expected ~${wanted.first} ms, got ${got.first} ms",
            )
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
