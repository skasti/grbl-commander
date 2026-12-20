package no.grblcommander.desktop.ui.components.controls.mpg

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlin.math.min

/** A controller-independent wheel; [onTicks] receives a nonzero signed tick count. */
@Composable
internal fun VirtualMpg(
    onTicks: (Int) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    onPointerMoved: () -> Unit = {},
    onGestureOwnerChanged: (PointerId?) -> Unit = {},
) {
    val reportTicks by rememberUpdatedState(onTicks)
    val reportMovement by rememberUpdatedState(onPointerMoved)
    val reportOwner by rememberUpdatedState(onGestureOwnerChanged)
    var rotationTicks by remember { mutableIntStateOf(0) }
    var active by remember { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme

    Canvas(
        modifier.size(240.dp)
            .semantics {
                contentDescription = "Virtual MPG wheel"
                if (!enabled) disabled()
            }
            .pointerInput(enabled) {
                if (!enabled) return@pointerInput
                awaitEachGesture {
                    val down = awaitFirstDown()
                    val mouse = down.type == PointerType.Mouse
                    if (mouse && !currentEvent.buttons.isPrimaryPressed) return@awaitEachGesture
                    if (!mouse && down.type != PointerType.Touch) return@awaitEachGesture

                    // Geometry is captured for the gesture. Leaving the circle does not release
                    // ownership. Compose keeps the original hit path for the pressed pointer.
                    val center = Offset(size.width / 2f, size.height / 2f)
                    val radius = min(size.width, size.height) / 2f
                    if ((down.position - center).getDistance() > radius) return@awaitEachGesture
                    val gesture = MpgGesture(
                        start = down.position.relativeTo(center),
                        distancePerTick = 2 * kotlin.math.PI * (handleOffset * radius).getDistance() / TICKS_PER_TURN,
                        directionGuardRadius = radius * 0.18,
                    )
                    down.consume()
                    active = true
                    var lastPosition = down.position
                    try {
                        reportOwner(down.id)
                        while (true) {
                            val event = awaitPointerEvent()
                            val owningChange = event.changes.firstOrNull { it.id == down.id }
                            val ended = owningChange == null || owningChange.isConsumed || !owningChange.pressed ||
                                (mouse && !event.buttons.isPrimaryPressed)

                            // Secondary touches never take over this gesture. The release event
                            // is consumed, and awaitEachGesture drains contacts still held.
                            event.changes.forEach { it.consume() }
                            if (ended) break

                            val position = requireNotNull(owningChange).position
                            if (position == lastPosition) continue
                            lastPosition = position
                            reportMovement()
                            val ticks = gesture.moveTo(position.relativeTo(center))
                            if (ticks != 0) {
                                rotationTicks = (rotationTicks + ticks % TICKS_PER_TURN) % TICKS_PER_TURN
                                reportTicks(ticks)
                            }
                        }
                    } finally {
                        active = false
                        reportOwner(null)
                    }
                }
            },
    ) {
        val radius = size.minDimension / 2
        val outline = colors.outline.copy(alpha = if (enabled) 1f else 0.45f)
        val accent = if (enabled) colors.primary else outline
        drawCircle(outline, radius)
        drawCircle(colors.surfaceContainerHighest, radius * 0.97f)
        drawCircle(colors.surfaceVariant, radius * 0.79f)

        rotate(rotationTicks * 360f / TICKS_PER_TURN) {
            repeat(TICKS_PER_TURN) { tick ->
                rotate(tick * 360f / TICKS_PER_TURN) {
                    val major = tick % 5 == 0
                    drawLine(
                        color = if (tick == 0) accent else outline,
                        start = center - Offset(0f, radius * (if (major) 0.80f else 0.86f)),
                        end = center - Offset(0f, radius * 0.93f),
                        strokeWidth = if (major) 2.dp.toPx() else 1.dp.toPx(),
                    )
                }
            }
            drawCircle(
                color = colors.surface,
                radius = radius * 0.15f,
                center = center + handleOffset * radius,
            )
        }

        drawCircle(if (active) accent else outline, radius * 0.06f)
    }
}

private fun Offset.relativeTo(center: Offset) =
    WheelPoint((x - center.x).toDouble(), (y - center.y).toDouble())

private const val TICKS_PER_TURN = 40
private val handleOffset = Offset(0.47f, 0.32f)
