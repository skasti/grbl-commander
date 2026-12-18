package no.grblcommander.desktop.ui.components.controls.mpg

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.changedToDownIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput

internal data class MpgTickEvent(val elapsedMillis: Long, val position: Offset, val ticks: Int)

/** Observe input before the wheel consumes it; only record gestures accepted by the wheel. */
internal class MpgTraceProbe {
    private var pendingDown: PointerInputChange? = null
    private var owner: PointerId? = null
    private var centre = Offset.Zero
    private var pixelsPerDp = 1f
    private var startMillis = 0L
    private val samples = mutableStateListOf<MpgTracePoint>()
    private val emissions = mutableStateListOf<MpgTickEvent>()

    val points: List<MpgTracePoint> get() = samples.toList()
    val ticks: List<MpgTickEvent> get() = emissions.toList()
    var active by mutableStateOf(false)
        private set

    fun onGestureActiveChanged(active: Boolean) {
        this.active = active
        if (active) {
            val down = checkNotNull(pendingDown)
            owner = down.id
            startMillis = down.uptimeMillis
            samples.clear()
            emissions.clear()
            samples.add(MpgTracePoint(0, (down.position - centre) / pixelsPerDp))
        } else {
            owner = null
        }
    }

    fun onTicks(ticks: Int) {
        val sample = samples.last()
        emissions.add(MpgTickEvent(sample.elapsedMillis, sample.position, ticks))
    }

    fun observe(modifier: Modifier): Modifier = modifier.pointerInput(this) {
        awaitPointerEventScope {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                val id = owner
                if (id == null) {
                    pendingDown = event.changes.firstOrNull { it.changedToDownIgnoreConsumed() }
                    centre = Offset(size.width / 2f, size.height / 2f)
                    pixelsPerDp = density
                } else {
                    val change = event.changes.firstOrNull { it.id == id } ?: continue
                    // A release can carry another position; the wheel only uses held samples.
                    val position = if (change.pressed) {
                        (change.position - centre) / pixelsPerDp
                    } else {
                        samples.last().position
                    }
                    val point = MpgTracePoint(change.uptimeMillis - startMillis, position)
                    if (point != samples.last()) samples.add(point)
                }
            }
        }
    }
}
