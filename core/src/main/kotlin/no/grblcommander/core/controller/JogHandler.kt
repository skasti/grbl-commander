package no.grblcommander.core.controller

import kotlinx.coroutines.flow.StateFlow
import no.grblcommander.machine.protocol.Axis

/** Manual motion inputs. Distance and feed use active controller units. */
interface JogHandler {
    enum class State { READY, CANCELLING, RECOVERING }

    /** True when connected and in Idle, Jog or Tool, independently of any active operation. */
    val enabled: Boolean

    /** Submitted or reported jog activity, not confirmation of physical motion. */
    val jogging: StateFlow<Boolean>

    /** Last admission or execution failure. A new accepted request clears it. */
    val failure: StateFlow<ControllerActionException?>

    var stepLength: Float
    var axis: Axis
    var feedRate: Float

    /**
     * Per-call overrides leave pulse settings unchanged. Finite steps share the bounded
     * incremental queue and can expire or be dropped. Only pulses trigger automatic renewal.
     * In explicit continuous mode only the sign of the length selects direction.
     */
    fun step(
        length: Float = stepLength,
        axis: Axis = this.axis,
        feedRate: Float = this.feedRate,
        continuous: Boolean = false,
    )

    /** One tick, either +1 or -1. Incremental ticks may be dropped on overflow or expiry. */
    fun pulse(direction: Int)

    /** Clear pulse history and request Jog Cancel even without a tracked jog. */
    fun jogCancel()
}
