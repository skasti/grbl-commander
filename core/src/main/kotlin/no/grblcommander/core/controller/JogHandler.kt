package no.grblcommander.core.controller

import kotlinx.coroutines.flow.StateFlow
import no.grblcommander.machine.session.JogRequest

/** Manual motion inputs. Distances are millimetres and feed is millimetres per minute. */
interface JogHandler {
    /** Last admission or execution failure. A new accepted request clears it. */
    val failure: StateFlow<ControllerActionException?>

    var stepLength: Float
    var axis: JogRequest.Axis
    var feedRate: Float

    /** Per-call overrides leave the pulse settings unchanged. Only the sign selects direction in continuous mode. */
    fun step(
        length: Float = stepLength,
        axis: JogRequest.Axis = this.axis,
        feedRate: Float = this.feedRate,
        continuous: Boolean = false,
    )

    /** One tick, either +1 or -1. */
    fun pulse(direction: Int)

    /** Stop owned motion and discard pulse history. Repeated calls are harmless. */
    fun jogCancel()
}
