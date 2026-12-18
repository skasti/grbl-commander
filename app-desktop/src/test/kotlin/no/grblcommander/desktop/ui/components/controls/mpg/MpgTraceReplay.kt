package no.grblcommander.desktop.ui.components.controls.mpg

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performTouchInput

internal enum class MpgReplayInput { Mouse, Touch }

/** Use input-event time, not wall-clock delays or the frame clock. Null cadence preserves raw samples. */
@OptIn(ExperimentalTestApi::class)
internal fun SemanticsNodeInteraction.replayMpgTrace(
    trace: MpgTrace,
    input: MpgReplayInput,
    stepMillis: Long? = null,
) {
    val points = stepMillis?.let(trace::sampled) ?: trace.points
    val start = points.first().position
    val segments = points.zipWithNext()
    when (input) {
        MpgReplayInput.Mouse -> performMouseInput {
            moveTo(center + start * density)
            press()
            for ((from, to) in segments) {
                moveTo(center + to.position * density, delayMillis = to.elapsedMillis - from.elapsedMillis)
            }
            release()
        }
        MpgReplayInput.Touch -> performTouchInput {
            down(center + start * density)
            for ((from, to) in segments) {
                moveTo(center + to.position * density, delayMillis = to.elapsedMillis - from.elapsedMillis)
            }
            up()
        }
    }
}
