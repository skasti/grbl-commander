package no.grblcommander.desktop.ui.components.controls.mpg

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithTag
import kotlin.math.abs
import kotlin.math.roundToLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import no.grblcommander.desktop.ui.runAtDiagnosticScreenshotSize
import org.junit.jupiter.api.Assertions.assertAll
import org.junit.jupiter.api.function.Executable

@OptIn(ExperimentalTestApi::class)
class MpgTraceReplayTest {
    @Test fun `replay measured and hand-shaped paths and capture the ticks`() = runAtDiagnosticScreenshotSize { screenshot ->
        val cases = realisticCases() + listOf(
            referenceCase(MpgReplayInput.Mouse, 8, 1, "Mouse · clockwise"),
            referenceCase(MpgReplayInput.Mouse, 16, -1, "Mouse · counter-clockwise"),
            referenceCase(MpgReplayInput.Touch, 16, 1, "Simulated touch"),
            reversalCase(),
            ReplayCase(
                panel = MpgTracePanel("Raw samples · batched ticks", "Mouse · original timestamps · 96 dp"),
                trace = referenceTrace(),
                input = MpgReplayInput.Mouse,
                stepMillis = null,
                expectedLengthDp = 96.0,
            ) { ticks ->
                assertEquals(listOf(120L to 1, 440L to 6), ticks.map { it.elapsedMillis to it.ticks })
            },
        )
        setContent { MpgTraceGallery(cases.map { it.panel }) }
        for (case in cases) {
            onNodeWithTag(case.panel.title).replayMpgTrace(case.trace, case.input, case.stepMillis)
        }
        screenshot("virtual-mpg-replay-collage")
        runOnIdle {
            assertAll(cases.map { case ->
                Executable {
                    assertAll(
                        case.panel.title,
                        Executable { assertFalse(case.panel.probe.active) },
                        Executable { assertEquals(case.expectedLengthDp, case.trace.lengthDp, 0.01) },
                        Executable {
                            assertEquals(
                                case.expectedLengthDp, MpgTrace(case.panel.probe.points).lengthDp, 0.02,
                                "Observed drag length changed",
                            )
                        },
                        Executable { case.verifyTicks(case.panel.probe.ticks) },
                    )
                }
            })
        }
    }

    private fun realisticCases() = listOf(
        sweepCase(
            "reference-hand-drawn", "Hand-drawn mouse reference", "Variable radius · hesitation · exits wheel",
            MpgReplayInput.Mouse, stepMillis = 8, lengthDp = 431.127, acquireTravelDp = 6.0, signedTicks = 35,
            holdMillis = 501L..579L,
        ),
        sweepCase(
            "quick-mouse-sweep", "Quick mouse sweep", "Counter-clockwise · accelerates, then eases off",
            MpgReplayInput.Mouse, stepMillis = 10, lengthDp = 325.789, acquireTravelDp = 6.0, signedTicks = -26,
        ),
        sweepCase(
            "loose-touch-sweep", "Loose simulated touch sweep", "Clockwise · radius widens, then tightens",
            MpgReplayInput.Touch, stepMillis = 12, lengthDp = 385.179, acquireTravelDp = 6.25, signedTicks = 31,
        ),
    )

    private fun sweepCase(
        file: String,
        title: String,
        detail: String,
        input: MpgReplayInput,
        stepMillis: Long,
        lengthDp: Double,
        acquireTravelDp: Double,
        signedTicks: Int,
        holdMillis: LongRange? = null,
    ): ReplayCase {
        val csv = checkNotNull(javaClass.getResource("/mpg-traces/$file.csv")) { "Missing MPG trace: $file" }
        val trace = parseMpgTrace(csv.readText())
        // These paths commit to one direction. The first leg is almost tangential (slightly
        // oblique for touch). Estimate the 6 dp acquisition from that leg, then locate the
        // crossings at 12 dp intervals by length along the independent CSV polyline.
        val sign = signedTicks.compareTo(0)
        val laterThresholds = (1..abs(signedTicks)).map { acquireTravelDp + 12.0 * it }
        val expected = crossingTimes(trace, laterThresholds).map { it to sign }
        return ReplayCase(
            MpgTracePanel(title, detail),
            trace, input, stepMillis, expectedLengthDp = lengthDp,
        ) { actual ->
            assertPulses(expected, actual, toleranceMillis = stepMillis + 3)
            if (holdMillis != null) {
                assertTrue(actual.none { it.elapsedMillis in holdMillis }, "A stationary hold emitted ticks")
            }
        }
    }

    private fun crossingTimes(trace: MpgTrace, thresholds: List<Double>): List<Long> = buildList {
        var traversed = 0.0
        for ((from, to) in trace.points.zipWithNext()) {
            val distance = (to.position - from.position).getDistance().toDouble()
            if (distance == 0.0) continue
            while (size < thresholds.size && thresholds[size] <= traversed + distance) {
                val ratio = (thresholds[size] - traversed) / distance
                add((from.elapsedMillis + (to.elapsedMillis - from.elapsedMillis) * ratio).roundToLong())
            }
            traversed += distance
        }
        check(size == thresholds.size) { "The expected ticks extend past the end of the input path" }
    }

    private fun reversalCase(): ReplayCase {
        val trace = MpgTrace(
            listOf(
                MpgTracePoint(0, Offset(80f, 0f)),
                MpgTracePoint(200, Offset(80f, 40f)),
                MpgTracePoint(460, Offset(80f, -12f)),
            ),
        )
        // Both legs are 0.2 dp/ms. At reversal, the tangent projects about 92%
        // of the vertical travel, so 12 dp of reverse intent takes ~13 dp (~65 ms).
        // Each subsequent 12 dp tick takes another 60 ms.
        val expected = listOf(90L to 1, 150L to 1, 325L to -1, 385L to -1, 445L to -1)
        return ReplayCase(
            MpgTracePanel("Sustained reversal", "Mouse · 8 ms samples · 92 dp"),
            trace, MpgReplayInput.Mouse, stepMillis = 8, expectedLengthDp = 92.0,
        ) { assertPulses(expected, it, toleranceMillis = 10) }
    }

    private fun referenceCase(input: MpgReplayInput, stepMillis: Long, sign: Int, title: String): ReplayCase {
        // 6 dp to acquire intent, then one tick per 12 dp. First leg is 0.2 dp/ms;
        // second leg is 0.3 dp/ms after an 80 ms hold. Allow one sample plus 2 ms
        // for the oblique intent projection and integer sample timestamps.
        val expected = listOf(90L, 220L, 260L, 300L, 340L, 380L, 420L).map { it to sign }
        return ReplayCase(
            MpgTracePanel(title, "$stepMillis ms samples · 96 dp · 80 ms hold"),
            referenceTrace(sign), input, stepMillis, expectedLengthDp = 96.0,
        ) { actual ->
            assertPulses(expected, actual, toleranceMillis = stepMillis + 2)
            assertTrue(actual.none { it.elapsedMillis in 120..200 }, "A stationary hold emitted ticks")
        }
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

    private data class ReplayCase(
        val panel: MpgTracePanel,
        val trace: MpgTrace,
        val input: MpgReplayInput,
        val stepMillis: Long?,
        val expectedLengthDp: Double,
        val verifyTicks: (List<MpgTickEvent>) -> Unit,
    )
}

internal fun referenceTrace(sign: Int = 1) = MpgTrace(
    listOf(
        MpgTracePoint(0, Offset(80f, 0f)),
        MpgTracePoint(120, Offset(80f, 24f * sign)),
        MpgTracePoint(200, Offset(80f, 24f * sign)),
        MpgTracePoint(440, Offset(152f, 24f * sign)),
    ),
)
