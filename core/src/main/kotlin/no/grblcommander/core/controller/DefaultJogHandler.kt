package no.grblcommander.core.controller

import java.time.Instant
import kotlin.time.Duration
import kotlin.time.TimeSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import no.grblcommander.core.controller.ControllerActionException.Reason
import no.grblcommander.machine.session.JogRequest
import no.grblcommander.machine.session.RealtimeCommand

internal class DefaultJogHandler(
    private val controller: Controller,
    private val gate: Any,
    private val now: () -> Instant,
    private val scope: CoroutineScope,
    clock: TimeSource = TimeSource.Monotonic,
) : JogHandler {
    private val origin = clock.markNow()
    private val pulses = PulseWindow()
    private var previous: JogRequest? = null
    private var identity: Controller.SessionIdentity? = null
    private var epoch = 0L
    private val error = MutableStateFlow<ControllerActionException?>(null)
    override val failure = error.asStateFlow()

    override var stepLength = 0.001f
        set(value) {
            require(value.isFinite() && value > 0)
            field = value
        }
    override var axis = JogRequest.Axis.X
    override var feedRate = 600f
        set(value) {
            require(value.isFinite() && value > 0)
            field = value
        }

    private val active get() = controller.activeOperation.value as? JogOperation

    override fun step(length: Float, axis: JogRequest.Axis, feedRate: Float, continuous: Boolean) {
        val request = request(length, axis, feedRate)
        synchronized(gate) {
            clearHistory()
            if (busy(request)) return
            start(request, continuous, null)
        }
    }

    override fun pulse(direction: Int) {
        require(direction == 1 || direction == -1)
        synchronized(gate) {
            val request = request(direction * stepLength, axis, feedRate)
            val current = active
            if (current != null && (!current.fromPulses || current.request != request || current.stopping)) {
                busy(request)
                return
            }
            val currentEpoch = controller.state.value.commandEpoch
            if (previous != request || identity != controller.sessionIdentity.value || epoch != currentEpoch) {
                clearHistory()
            }
            epoch = currentEpoch
            previous = request
            identity = controller.sessionIdentity.value
            val arrival = origin.elapsedNow()
            val interval = PulseWindow.interval(stepLength, feedRate)
            val fast = pulses.record(arrival, interval)
            val deadline = arrival + PulseWindow.timeout(interval)
            if (current == null) {
                start(request, false, if (fast) deadline else null, fromPulses = true)
            } else if (fast || current.deadline.value != null) {
                current.renew(arrival, deadline)
            }
            // At capacity ticks update cadence only. Never enqueue displacement.
        }
    }

    private fun request(length: Float, axis: JogRequest.Axis, feed: Float) =
        JogRequest(axis, length.toString().toDouble(), feed.toString().toDouble())

    private fun busy(request: JogRequest): Boolean {
        val current = active ?: return false
        if (current.request.axis != request.axis ||
            (current.request.distanceMm < 0) != (request.distanceMm < 0)
        ) jogCancel()
        error.value = ControllerActionException(Reason.NOT_SENT, "Jog already active")
        return true
    }

    private fun start(request: JogRequest, continuous: Boolean, deadline: Duration?, fromPulses: Boolean = false) {
        error.value = null
        val operation = JogOperation(request, continuous, fromPulses, deadline, origin, now) { failure ->
            synchronized(gate) {
                clearHistory()
                error.value = failure
            }
        }
        try {
            controller.run(operation)
        } catch (failure: IllegalStateException) {
            clearHistory()
            error.value = ControllerActionException(Reason.NOT_SENT, failure.message ?: "Jog unavailable", failure)
        }
    }

    override fun jogCancel() {
        synchronized(gate) { clearHistory() }
        // Capture the current session before returning to the caller, including when no jog is tracked.
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            val result = controller.sendRealtime(RealtimeCommand.JOG_CANCEL)
            error.value = ControllerActionException.from(result)
        }
    }

    private fun clearHistory() {
        previous = null
        pulses.clear()
    }
}
