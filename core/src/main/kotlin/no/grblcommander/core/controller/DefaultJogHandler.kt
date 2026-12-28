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
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import no.grblcommander.core.controller.ControllerActionException.Reason
import no.grblcommander.core.controller.JogHandler.State
import no.grblcommander.machine.protocol.Axis
import no.grblcommander.machine.protocol.ControllerStateType
import no.grblcommander.machine.session.JogRequest
import no.grblcommander.machine.session.MachineSession
import no.grblcommander.machine.session.MachineSnapshot
import no.grblcommander.machine.session.RealtimeOutcome

private val segmentDuration = 200.milliseconds
private val cancelConfirmationTimeout = 1.seconds
private val maxStepAge = 200.milliseconds
private const val MAX_PENDING_STEPS = 5

internal class DefaultJogHandler(
    private val scope: CoroutineScope,
    private val gate: Any,
    private val sessionFlow: StateFlow<MachineSession?>,
    clock: TimeSource = TimeSource.Monotonic,
) : JogHandler {
    private class StepSeries(val epoch: Long, val request: JogRequest, val fromPulse: Boolean)
    private data class PendingStep(val series: StepSeries, val arrival: Duration)

    private val origin = clock.markNow()
    private val pulses = PulseWindow()
    private val pending = Channel<PendingStep>(MAX_PENDING_STEPS)
    private val motion = CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext[Job]))
    private var series: StepSeries? = null
    private var worker: Job? = null
    private var renewal: Job? = null
    private var timeout: Job? = null
    private var state = State.READY
    private var resumeAtReport = 0L
    private val error = MutableStateFlow<ControllerActionException?>(null)
    override val failure = error.asStateFlow()

    private val active = MutableStateFlow(false)
    override val jogging = active.asStateFlow()

    // Guarded by gate. Several callers can be waiting for the session's serialized jog writer.
    private val awaitingReply = mutableSetOf<Long>()
    private var lastMove = 0L
    private var reportBoundary = -1L

    private val session get() = sessionFlow.value!!
    private val sessionState get() = session.state.value
    private val connected: Boolean
        get() = synchronized(gate) {
            sessionFlow.value?.state?.value?.connection == MachineSnapshot.Connection.CONNECTED
        }
    private val sessionEpoch get() = synchronized(gate) {
        sessionFlow.value?.normalCommandEpoch ?: -1L
    }

    init {
        scope.launch {
            try {
                sessionFlow.collectLatest { target ->
                    target?.state?.collect { snapshot -> synchronized(gate) { updateActivity(snapshot) } }
                        ?: synchronized(gate) { clearActivity() }
                }
            } finally {
                // Controller shutdown may cancel collection before the null session is delivered.
                synchronized(gate) { clearActivity() }
            }
        }
    }

    private fun clearActivity() {
        awaitingReply.clear()
        reportBoundary = -1L
        active.value = false
    }

    private fun updateActivity(snapshot: MachineSnapshot? = sessionState, confirmedCancel: Boolean = false) {
        if (snapshot == null) return clearActivity()
        if (snapshot.connection != MachineSnapshot.Connection.CONNECTED || snapshot.resetInProgress) {
            awaitingReply.clear()
            reportBoundary = snapshot.reportSequence
            active.value = false
            return
        }
        if (snapshot.status != null && snapshot.reportSequence > reportBoundary && awaitingReply.isEmpty()) {
            active.value = snapshot.inState(ControllerStateType.JOG)
        } else if (confirmedCancel) {
            active.value = false
        }
    }

    override val enabled: Boolean
        get() = synchronized(gate) {
            connected && sessionState.inState(
                ControllerStateType.IDLE,
                ControllerStateType.JOG,
                ControllerStateType.TOOL
            )
        }

    override var stepLength = 0.01f
        set(value) {
            require(value.isFinite() && value > 0)
            field = value
        }
    override var axis = Axis.X
    override var feedRate = 600f
        set(value) {
            require(value.isFinite() && value > 0)
            field = value
        }

    override fun step(length: Float, axis: Axis, feedRate: Float, continuous: Boolean) {
        synchronized(gate) {
            if (!acceptInput()) return
            val request = request(length, axis, feedRate)
            if (continuous) {
                stopInput()
                startContinuous(request, sessionEpoch)
            } else {
                val source = selectSeries(request, fromPulse = false) ?: return
                enqueue(source, origin.elapsedNow())
            }
        }
    }

    private fun selectSeries(request: JogRequest, fromPulse: Boolean): StepSeries? {
        val epoch = sessionEpoch
        val current = series?.takeIf { it.epoch == epoch }
        if (current?.request == request && current.fromPulse == fromPulse) return current
        if (fromPulse && timeout != null && current != null) {
            jogCancel()
            return null
        }
        stopInput()
        return StepSeries(epoch, request, fromPulse).also { series = it }
    }

    override fun pulse(direction: Int) {
        synchronized(gate) {
            if (!acceptInput()) return
            require(direction == 1 || direction == -1)
            val request = request(direction * stepLength, axis, feedRate)
            val source = selectSeries(request, fromPulse = true) ?: return
            val interval = PulseWindow.interval(stepLength, feedRate)
            val fast = pulses.record(origin.elapsedNow(), interval)
            if (timeout != null) return
            if (fast) {
                discardPending()
                // An undispatched jog can be rejected before startContinuous returns.
                timeout = monitorPulses(source, PulseWindow.timeout(interval))
                startContinuous(request, source.epoch)
            } else {
                enqueue(source, pulses.lastPulse)
            }
        }
    }

    private fun enqueue(source: StepSeries, arrival: Duration) {
        // Keep the existing FIFO when full. Never suspend the input caller.
        if (pending.trySend(PendingStep(source, arrival)).isFailure) return
        if (worker?.isActive != true) {
            motion.launch(start = CoroutineStart.UNDISPATCHED) {
                worker = coroutineContext[Job]
                consumeSteps()
            }
        }
    }

    private suspend fun CoroutineScope.consumeSteps() {
        while (true) {
            val source = synchronized(gate) {
                if (worker !== coroutineContext[Job]) return
                // Retire under the same gate as enqueue so the next idle step starts immediately.
                val (source, arrival) = pending.tryReceive().getOrNull() ?: run {
                    worker = null
                    return
                }
                if (series !== source || timeout != null || origin.elapsedNow() - arrival >= maxStepAge) {
                    return@synchronized null
                }
                if (!enabled || sessionEpoch != source.epoch) {
                    stopInput()
                    return@synchronized null
                }
                error.value = null
                source
            } ?: continue
            val failure = sendMove(source.request, source.epoch) ?: continue
            synchronized(gate) {
                if (worker !== coroutineContext[Job]) return
                // Input may have changed while this worker was waiting for the reply.
                if (series?.epoch == source.epoch) {
                    stopInput()
                    error.value = failure
                }
            }
        }
    }

    private fun discardPending() {
        while (pending.tryReceive().isSuccess) {
            // Drop each unsent step without closing the shared channel.
        }
    }

    private fun monitorPulses(source: StepSeries, limit: Duration) = motion.launch {
        while (true) {
            val remaining = synchronized(gate) {
                if (!isActive || series !== source) return@launch
                if (sessionEpoch != source.epoch) {
                    stopInput()
                    return@launch
                }
                val elapsed = origin.elapsedNow() - pulses.lastPulse
                if (elapsed >= limit) {
                    scope.launch(start = CoroutineStart.UNDISPATCHED) { cancel(publishFailure = true, epoch = source.epoch) }
                    return@launch
                }
                limit - elapsed
            }
            delay(remaining)
        }
    }

    private fun request(length: Float, axis: Axis, feed: Float) =
        JogRequest(axis, length.toString().toDouble(), feed.toString().toDouble())

    private fun acceptInput(): Boolean {
        if (!enabled) {
            stopInput()
            error.value = ControllerActionException(Reason.NOT_SENT, "Jog unavailable")
            return false
        }
        if (state == State.CANCELLING) return false
        if (state == State.RECOVERING) {
            val snapshot = sessionState
            if (!snapshot.normalCommandsSynchronized || snapshot.reportSequence < resumeAtReport ||
                !snapshot.inState(ControllerStateType.IDLE, ControllerStateType.TOOL)
            ) return false
            state = State.READY
        }
        return true
    }

    private suspend fun sendMove(move: JogRequest, epoch: Long): ControllerActionException? {
        val context = currentCoroutineContext()
        val id = synchronized(gate) {
            context.ensureActive()
            updateActivity()
            val moveId = ++lastMove
            awaitingReply.add(moveId)
            reportBoundary = maxOf(reportBoundary, sessionState.reportSequence)
            active.value = true
            moveId
        }
        var sequence: Long? = null
        return try {
            val reply = session.jog(move, expectedEpoch = epoch)
            sequence = reply.reportSequence
            if (reply.accepted) null else ControllerActionException(Reason.REJECTED, "error:${reply.errorCode}")
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            ControllerActionException(Reason.UNCONFIRMED, failure.message ?: "Jog interrupted", failure)
        } finally {
            synchronized(gate) {
                // Abandoning a transmitted line can change the epoch. Its pre-cancel Idle
                // report still predates completion, so record the boundary in either epoch.
                if (awaitingReply.remove(id)) {
                    reportBoundary = maxOf(reportBoundary, sequence ?: sessionState.reportSequence)
                    updateActivity()
                }
            }
        }
    }

    private fun startContinuous(request: JogRequest, epoch: Long) {
        error.value = null
        val distance = request.feedRate * segmentDuration.inWholeMilliseconds / 60_000.0
        val move = request.copy(distance = distance.withSign(request.distance))
        motion.launch(start = CoroutineStart.UNDISPATCHED) {
            renewal = coroutineContext[Job]
            do {
                sendMove(move, epoch)?.let { failure ->
                    synchronized(gate) {
                        if (renewal !== coroutineContext[Job]) return@launch
                        if (failure.reason == Reason.REJECTED) stopInput()
                        error.value = failure
                    }
                    return@launch
                }
                delay(segmentDuration)
            } while (enabled && sessionEpoch == epoch)
        }
    }

    override fun jogCancel() {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            cancel(publishFailure = true)
        }
    }

    suspend fun cancel(publishFailure: Boolean = false, epoch: Long? = null): RealtimeOutcome {
        return synchronized(gate) {
            if (!connected) {
                return setError(publishFailure, RealtimeOutcome.Unavailable("No controller connected"))
            }
            if (state == State.CANCELLING) return RealtimeOutcome.Unavailable("Jog cancellation already in progress")
            state = State.CANCELLING
            // Admit the cancel before stopping jobs that can retire its epoch.
            motion.async(start = CoroutineStart.UNDISPATCHED) {
                cancelMoves(epoch ?: sessionEpoch, publishFailure)
            }.also { stopMoves() }
        }.await()
    }

    private fun <T: RealtimeOutcome?> setError(
        publishFailure: Boolean,
        outcome: T
    ): T {
        if (outcome == null) return outcome
        if (publishFailure) error.value = ControllerActionException.from(outcome)
        return outcome
    }

    private suspend fun cancelMoves(epoch: Long, publishFailure: Boolean): RealtimeOutcome {
        val context = currentCoroutineContext()
        val outcome = runCatching { session.jogCancel(epoch, cancelConfirmationTimeout) }
        synchronized(gate) {
            context.ensureActive()
            val reply = outcome.getOrNull()
            state = State.RECOVERING
            resumeAtReport = (reply as? RealtimeOutcome.Success)?.reportSequence
                ?: (sessionState.reportSequence + 1)
            if (reply is RealtimeOutcome.Success) {
                awaitingReply.clear()
                reportBoundary = maxOf(reportBoundary, reply.reportSequence)
                updateActivity(confirmedCancel = true)
            }
            setError(publishFailure, reply)
        }
        return outcome.getOrThrow()
    }

    fun stopJogging() {
        motion.coroutineContext.cancelChildren()
        stopMoves()
        state = State.READY
        clearActivity()
    }

    private fun stopMoves() {
        worker?.cancel()
        worker = null
        stopInput()
    }

    private fun stopInput() {
        timeout?.cancel()
        timeout = null
        renewal?.cancel()
        renewal = null
        series = null
        discardPending()
        pulses.clear()
    }
}
