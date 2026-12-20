package no.grblcommander.core.controller

import kotlin.math.withSign
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import no.grblcommander.core.controller.ControllerActionException.Reason
import no.grblcommander.machine.protocol.ControllerStateType
import no.grblcommander.machine.session.JogRequest
import no.grblcommander.machine.session.MachineSession
import no.grblcommander.machine.session.RealtimeOutcome

private val segmentDuration = 200.milliseconds
private val cancelConfirmationTimeout = 1.seconds

internal class DefaultJogHandler(
    private val scope: CoroutineScope,
    private val gate: Any,
    private val session: () -> MachineSession?,
    clock: TimeSource = TimeSource.Monotonic,
) : JogHandler {
    private val origin = clock.markNow()
    private val pulses = PulseWindow()
    private var previous: JogRequest? = null
    private var renewal: Job? = null
    private var timeout: Job? = null
    private val error = MutableStateFlow<ControllerActionException?>(null)
    override val failure = error.asStateFlow()

    override val enabled: Boolean
        get() = synchronized(gate) {
            session()?.state?.value?.inState(
                ControllerStateType.IDLE, ControllerStateType.JOG, ControllerStateType.TOOL,
            ) == true
        }

    override var stepLength = 0.01f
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

    override fun step(length: Float, axis: JogRequest.Axis, feedRate: Float, continuous: Boolean) {
        val request = request(length, axis, feedRate)
        synchronized(gate) {
            stopInput()
            dispatch(inputSession() ?: return, request, continuous)
        }
    }

    override fun pulse(direction: Int) {
        require(direction == 1 || direction == -1)
        synchronized(gate) {
            val target = inputSession() ?: return
            val request = request(direction * stepLength, axis, feedRate)
            if (previous != request) {
                if (timeout != null) return jogCancel()
                stopInput()
                previous = request
            }
            val interval = PulseWindow.interval(stepLength, feedRate)
            val fast = pulses.record(origin.elapsedNow(), interval)
            if (timeout != null) return
            dispatch(target, request, continuous = fast)
            if (fast) timeout = monitorPulses(PulseWindow.timeout(interval))
        }
    }

    private fun monitorPulses(limit: Duration) = scope.launch {
        while (true) {
            val remaining = synchronized(gate) {
                if (!isActive) return@launch
                val elapsed = origin.elapsedNow() - pulses.lastPulse
                if (elapsed >= limit) {
                    jogCancel()
                    return@launch
                }
                limit - elapsed
            }
            delay(remaining)
        }
    }

    private fun request(length: Float, axis: JogRequest.Axis, feed: Float) =
        JogRequest(axis, length.toString().toDouble(), feed.toString().toDouble())

    private fun inputSession(): MachineSession? {
        if (enabled) return session()
        stopInput()
        error.value = ControllerActionException(Reason.NOT_SENT, "Jog unavailable")
        return null
    }

    private fun dispatch(target: MachineSession, request: JogRequest, continuous: Boolean) {
        val epoch = target.normalCommandEpoch
        error.value = null
        val move = if (continuous) {
            val distance = request.feedMmPerMinute * segmentDuration.inWholeMilliseconds / 60_000.0
            request.copy(distanceMm = distance.withSign(request.distanceMm))
        } else request
        val job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                do {
                    val reply = target.jog(move, expectedEpoch = epoch)
                    if (!reply.accepted) {
                        error.value = ControllerActionException(Reason.REJECTED, "error:${reply.errorCode}")
                        return@launch
                    }
                    if (continuous) delay(segmentDuration)
                } while (continuous && enabled && target.normalCommandEpoch == epoch)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                error.value = ControllerActionException(Reason.UNCONFIRMED, failure.message ?: "Jog interrupted", failure)
            }
        }
        if (continuous) renewal = job
    }

    override fun jogCancel() {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            error.value = ControllerActionException.from(cancel())
        }
    }

    suspend fun cancel(): RealtimeOutcome {
        val target = synchronized(gate) {
            stopInput()
            session()
        }
        return target?.jogCancel(confirmationTimeout = cancelConfirmationTimeout)
            ?: RealtimeOutcome.Unavailable("No controller connected")
    }

    fun stopInput() {
        timeout?.cancel()
        timeout = null
        renewal?.cancel()
        renewal = null
        previous = null
        pulses.clear()
    }
}
