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
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import no.grblcommander.core.controller.ControllerActionException.Reason
import no.grblcommander.machine.protocol.ControllerStateType
import no.grblcommander.machine.session.JogRequest
import no.grblcommander.machine.session.MachineSession
import no.grblcommander.machine.session.MachineSnapshot
import no.grblcommander.machine.session.RealtimeOutcome

private val segmentDuration = 200.milliseconds
private val cancelConfirmationTimeout = 1.seconds
private val maxPulseAge = 200.milliseconds
private const val MAX_PENDING_PULSES = 5

internal class DefaultJogHandler(
    private val scope: CoroutineScope,
    private val gate: Any,
    private val session: StateFlow<MachineSession?>,
    clock: TimeSource = TimeSource.Monotonic,
) : JogHandler {
    private class PulseSeries(val target: MachineSession, val epoch: Long, val request: JogRequest)
    private data class Pulse(val series: PulseSeries, val arrival: Duration)

    private val origin = clock.markNow()
    private val pulses = PulseWindow()
    private val pending = Channel<Pulse>(MAX_PENDING_PULSES)
    private var series: PulseSeries? = null
    private var worker: Job? = null
    private var renewal: Job? = null
    private var timeout: Job? = null
    private val error = MutableStateFlow<ControllerActionException?>(null)
    override val failure = error.asStateFlow()

    private val active = MutableStateFlow(false)
    override val jogging = active.asStateFlow()

    // Guarded by gate. Several callers can be waiting for the session's serialized jog writer.
    private val awaitingReply = mutableSetOf<Long>()
    private var activitySession: MachineSession? = null
    private var lastMove = 0L
    private var activityEpoch = -1L
    private var reportBoundary = -1L

    init {
        scope.launch {
            try {
                session.collectLatest { target ->
                    if (target == null) {
                        synchronized(gate) { updateActivity() }
                    } else {
                        target.state.collect { synchronized(gate) { updateActivity() } }
                    }
                }
            } finally {
                // Controller shutdown may cancel collection before the null session is delivered.
                synchronized(gate) { clearActivity() }
            }
        }
    }

    private fun clearActivity() {
        activitySession = null
        awaitingReply.clear()
        reportBoundary = -1L
        active.value = false
    }

    // A submission can reach the gate before collectLatest has switched sessions.
    private fun updateActivity(confirmedCancel: Boolean = false) {
        val target = session.value
        if (target == null) return clearActivity()
        if (activitySession !== target) {
            clearActivity()
            activitySession = target
        }
        val snapshot = target.state.value
        if (snapshot.connection != MachineSnapshot.Connection.CONNECTED || snapshot.resetInProgress) {
            awaitingReply.clear()
            reportBoundary = snapshot.reportSequence
            active.value = false
            return
        }
        if (activityEpoch != snapshot.commandEpoch) {
            activityEpoch = snapshot.commandEpoch
            awaitingReply.clear()
        }
        if (snapshot.status != null && snapshot.reportSequence > reportBoundary && awaitingReply.isEmpty()) {
            active.value = snapshot.inState(ControllerStateType.JOG)
        } else if (confirmedCancel) {
            active.value = false
        }
    }

    override val enabled: Boolean
        get() = synchronized(gate) {
            session.value?.state?.value?.inState(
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
            val epoch = target.normalCommandEpoch
            val current = series?.takeIf { it.target === target && it.epoch == epoch }
            val source = if (current?.request == request) current else {
                if (timeout != null && current != null) return jogCancel()
                stopInput()
                PulseSeries(target, epoch, request).also { series = it }
            }
            val interval = PulseWindow.interval(stepLength, feedRate)
            val fast = pulses.record(origin.elapsedNow(), interval)
            if (timeout != null) return
            if (fast) {
                discardPending()
                // An undispatched jog can be rejected before dispatch returns.
                timeout = monitorPulses(source, PulseWindow.timeout(interval))
                dispatch(target, request, continuous = true, epoch = epoch)
            } else {
                // Keep the existing FIFO when full. Never suspend the input caller.
                if (pending.trySend(Pulse(source, pulses.lastPulse)).isFailure) return
                if (worker?.isActive != true) {
                    worker = scope.launch(start = CoroutineStart.UNDISPATCHED) { consumePulses() }
                }
            }
        }
    }

    private suspend fun consumePulses() {
        for ((source, arrival) in pending) {
            val admitted = synchronized(gate) {
                if (series !== source || timeout != null || origin.elapsedNow() - arrival >= maxPulseAge) {
                    return@synchronized false
                }
                if (!enabled || source.target.normalCommandEpoch != source.epoch) {
                    stopInput()
                    return@synchronized false
                }
                error.value = null
                true
            }
            if (!admitted) continue
            val failure = sendMove(source.target, source.request, source.epoch) ?: continue
            synchronized(gate) {
                if (series === source) {
                    stopInput()
                    error.value = failure
                }
            }
        }
    }

    private fun discardPending() {
        while (pending.tryReceive().isSuccess) {
            // Drop each unsent pulse without closing the shared channel.
        }
    }

    private fun monitorPulses(source: PulseSeries, limit: Duration) = scope.launch {
        while (true) {
            val remaining = synchronized(gate) {
                if (!isActive || series !== source) return@launch
                if (source.target.normalCommandEpoch != source.epoch) {
                    stopInput()
                    return@launch
                }
                val elapsed = origin.elapsedNow() - pulses.lastPulse
                if (elapsed >= limit) {
                    // Admit the cancel before cancelling a pending jog can retire its epoch.
                    scope.launch(start = CoroutineStart.UNDISPATCHED) {
                        error.value = ControllerActionException.from(
                            cancelMoves(source.target, source.epoch)
                        )
                    }
                    stopJogging()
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
        if (enabled) return session.value
        stopInput()
        error.value = ControllerActionException(Reason.NOT_SENT, "Jog unavailable")
        return null
    }

    private suspend fun sendMove(target: MachineSession, move: JogRequest, epoch: Long): ControllerActionException? {
        val id = synchronized(gate) {
            if (target !== session.value || epoch != target.normalCommandEpoch) {
                return ControllerActionException(Reason.NOT_SENT, "Jog session changed")
            }
            updateActivity()
            val moveId = ++lastMove
            awaitingReply.add(moveId)
            reportBoundary = maxOf(reportBoundary, target.state.value.reportSequence)
            active.value = true
            moveId
        }
        var sequence: Long? = null
        return try {
            val reply = target.jog(move, expectedEpoch = epoch)
            sequence = reply.reportSequence
            if (reply.accepted) null else ControllerActionException(Reason.REJECTED, "error:${reply.errorCode}")
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            ControllerActionException(Reason.UNCONFIRMED, failure.message ?: "Jog interrupted", failure)
        } finally {
            synchronized(gate) {
                if (awaitingReply.remove(id) && target === session.value && epoch == target.normalCommandEpoch) {
                    reportBoundary = maxOf(reportBoundary, sequence ?: target.state.value.reportSequence)
                    updateActivity()
                }
            }
        }
    }

    private fun dispatch(
        target: MachineSession,
        request: JogRequest,
        continuous: Boolean,
        epoch: Long = target.normalCommandEpoch,
    ) {
        error.value = null
        val move = if (continuous) {
            val distance = request.feedMmPerMinute * segmentDuration.inWholeMilliseconds / 60_000.0
            request.copy(distanceMm = distance.withSign(request.distanceMm))
        } else request
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            if (continuous) renewal = coroutineContext[Job]
            do {
                sendMove(target, move, epoch)?.let { failure ->
                    synchronized(gate) {
                        if (continuous && renewal !== coroutineContext[Job]) return@launch
                        if (continuous && failure.reason == Reason.REJECTED) stopInput()
                        error.value = failure
                    }
                    return@launch
                }
                if (continuous) delay(segmentDuration)
            } while (continuous && enabled && target.normalCommandEpoch == epoch)
        }
    }

    override fun jogCancel() {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            error.value = ControllerActionException.from(cancel())
        }
    }

    suspend fun cancel(): RealtimeOutcome {
        val target = synchronized(gate) {
            stopJogging()
            session.value
        }
        return target?.let { cancelMoves(it, it.normalCommandEpoch) }
            ?: RealtimeOutcome.Unavailable("No controller connected")
    }

    private suspend fun cancelMoves(target: MachineSession, epoch: Long): RealtimeOutcome {
        val through = synchronized(gate) { lastMove }
        val result = target.jogCancel(epoch, cancelConfirmationTimeout)
        if (result is RealtimeOutcome.Success) synchronized(gate) {
            if (target === session.value) {
                awaitingReply.removeAll { it <= through }
                if (lastMove == through) reportBoundary = maxOf(reportBoundary, result.reportSequence)
                updateActivity(confirmedCancel = lastMove == through)
            }
        }
        return result
    }

    private fun stopJogging() {
        worker?.cancel()
        worker = null
        stopInput()
    }

    fun stopInput() {
        timeout?.cancel()
        timeout = null
        renewal?.cancel()
        renewal = null
        series = null
        discardPending()
        pulses.clear()
    }
}
