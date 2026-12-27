package no.grblcommander.core.controller

import kotlin.math.withSign
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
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
    private val session: StateFlow<MachineSession?>,
    clock: TimeSource = TimeSource.Monotonic,
) : JogHandler {
    private class StepSeries(val target: MachineSession, val epoch: Long, val request: JogRequest, val fromPulse: Boolean)
    private data class PendingStep(val series: StepSeries, val arrival: Duration)
    private sealed interface JogAdmission {
        val target: MachineSession?

        data object Ready : JogAdmission {
            override val target: MachineSession? = null
        }

        class Cancelling(override val target: MachineSession, var publishFailure: Boolean) : JogAdmission {
            val result = CompletableDeferred<RealtimeOutcome>()
        }

        data class Recovering(override val target: MachineSession, val resumeAtReport: Long) : JogAdmission
    }

    private sealed interface AdmissionEvent {
        data object SessionObserved : AdmissionEvent
        data object InputRequested : AdmissionEvent
        data class CancelStarted(val request: JogAdmission.Cancelling) : AdmissionEvent
        data class CancelFinished(val request: JogAdmission.Cancelling, val reply: RealtimeOutcome?) : AdmissionEvent
    }

    private val origin = clock.markNow()
    private val pulses = PulseWindow()
    private val pending = Channel<PendingStep>(MAX_PENDING_STEPS)
    private var series: StepSeries? = null
    private var worker: Job? = null
    private var renewal: Job? = null
    private var timeout: Job? = null
    private var admission: JogAdmission = JogAdmission.Ready
    private val error = MutableStateFlow<ControllerActionException?>(null)
    override val failure = error.asStateFlow()

    private val active = MutableStateFlow(false)
    override val jogging = active.asStateFlow()

    // Guarded by gate. Several callers can be waiting for the session's serialized jog writer.
    private val awaitingReply = mutableSetOf<Long>()
    private var activitySession: MachineSession? = null
    private var lastMove = 0L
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
        transitionAdmission(AdmissionEvent.SessionObserved)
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
    override var axis = Axis.X
    override var feedRate = 600f
        set(value) {
            require(value.isFinite() && value > 0)
            field = value
        }

    override fun step(length: Float, axis: Axis, feedRate: Float, continuous: Boolean) {
        val request = request(length, axis, feedRate)
        synchronized(gate) {
            val target = inputSession() ?: return
            if (continuous) {
                stopInput()
                startContinuous(target, request, target.normalCommandEpoch)
            } else {
                val source = selectSeries(target, request, fromPulse = false) ?: return
                enqueue(source, origin.elapsedNow())
            }
        }
    }

    private fun selectSeries(target: MachineSession, request: JogRequest, fromPulse: Boolean): StepSeries? {
        val epoch = target.normalCommandEpoch
        val current = series?.takeIf { it.target === target && it.epoch == epoch }
        if (current?.request == request && current.fromPulse == fromPulse) return current
        if (fromPulse && timeout != null && current != null) {
            jogCancel()
            return null
        }
        stopInput()
        return StepSeries(target, epoch, request, fromPulse).also { series = it }
    }

    override fun pulse(direction: Int) {
        require(direction == 1 || direction == -1)
        synchronized(gate) {
            val target = inputSession() ?: return
            val request = request(direction * stepLength, axis, feedRate)
            val source = selectSeries(target, request, fromPulse = true) ?: return
            val interval = PulseWindow.interval(stepLength, feedRate)
            val fast = pulses.record(origin.elapsedNow(), interval)
            if (timeout != null) return
            if (fast) {
                discardPending()
                // An undispatched jog can be rejected before startContinuous returns.
                timeout = monitorPulses(source, PulseWindow.timeout(interval))
                startContinuous(target, request, source.epoch)
            } else {
                enqueue(source, pulses.lastPulse)
            }
        }
    }

    private fun enqueue(source: StepSeries, arrival: Duration) {
        // Keep the existing FIFO when full. Never suspend the input caller.
        if (pending.trySend(PendingStep(source, arrival)).isFailure) return
        if (worker?.isActive != true) {
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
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
                if (!enabled || source.target.normalCommandEpoch != source.epoch) {
                    stopInput()
                    return@synchronized null
                }
                error.value = null
                source
            } ?: continue
            val failure = sendMove(source.target, source.request, source.epoch) ?: continue
            synchronized(gate) {
                if (worker !== coroutineContext[Job]) return
                // Input may have changed while this worker was waiting for the reply.
                val current = series
                if (current?.target === source.target && current.epoch == source.epoch) {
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

    private fun monitorPulses(source: StepSeries, limit: Duration) = scope.launch {
        while (true) {
            val remaining = synchronized(gate) {
                if (!isActive || series !== source) return@launch
                if (source.target.normalCommandEpoch != source.epoch) {
                    stopInput()
                    return@launch
                }
                val elapsed = origin.elapsedNow() - pulses.lastPulse
                if (elapsed >= limit) {
                    requestCancellation(source.target, source.epoch, publishFailure = true)
                    return@launch
                }
                limit - elapsed
            }
            delay(remaining)
        }
    }

    private fun request(length: Float, axis: Axis, feed: Float) =
        JogRequest(axis, length.toString().toDouble(), feed.toString().toDouble())

    // Call with gate held. Returns true when the event changes the admission state.
    private fun transitionAdmission(event: AdmissionEvent): Boolean {
        val current = admission
        val target = session.value
        val snapshot = target?.state?.value
        admission = when (event) {
            AdmissionEvent.SessionObserved, AdmissionEvent.InputRequested -> when {
                current.target !== target || snapshot?.resetInProgress == true -> JogAdmission.Ready
                event == AdmissionEvent.InputRequested && current is JogAdmission.Recovering &&
                    snapshot != null && snapshot.normalCommandsSynchronized &&
                    snapshot.reportSequence >= current.resumeAtReport &&
                    snapshot.inState(ControllerStateType.IDLE, ControllerStateType.TOOL) -> JogAdmission.Ready
                else -> current
            }

            is AdmissionEvent.CancelStarted -> event.request
            is AdmissionEvent.CancelFinished -> if (current === event.request && target === event.request.target && snapshot != null) {
                val resumeAtReport = (event.reply as? RealtimeOutcome.Success)?.reportSequence
                    ?: snapshot.reportSequence + 1
                JogAdmission.Recovering(event.request.target, resumeAtReport)
            } else {
                current
            }
        }
        return admission !== current
    }

    private fun inputSession(): MachineSession? {
        transitionAdmission(AdmissionEvent.InputRequested)
        if (admission != JogAdmission.Ready) return null
        val target = session.value
        if (target != null && enabled) return target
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
                // Abandoning a transmitted line can change the epoch. Its pre-cancel Idle
                // report still predates completion, so record the boundary in either epoch.
                if (awaitingReply.remove(id) && target === session.value) {
                    reportBoundary = maxOf(reportBoundary, sequence ?: target.state.value.reportSequence)
                    updateActivity()
                }
            }
        }
    }

    private fun startContinuous(target: MachineSession, request: JogRequest, epoch: Long) {
        error.value = null
        val distance = request.feedRate * segmentDuration.inWholeMilliseconds / 60_000.0
        val move = request.copy(distance = distance.withSign(request.distance))
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            renewal = coroutineContext[Job]
            do {
                sendMove(target, move, epoch)?.let { failure ->
                    synchronized(gate) {
                        if (renewal !== coroutineContext[Job]) return@launch
                        if (failure.reason == Reason.REJECTED) stopInput()
                        error.value = failure
                    }
                    return@launch
                }
                delay(segmentDuration)
            } while (enabled && target.normalCommandEpoch == epoch)
        }
    }

    override fun jogCancel() {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            cancel(publishFailure = true)
        }
    }

    suspend fun cancel(publishFailure: Boolean = false): RealtimeOutcome {
        val request = synchronized(gate) {
            val target = session.value
            if (target == null) {
                val outcome = RealtimeOutcome.Unavailable("No controller connected")
                if (publishFailure) error.value = ControllerActionException.from(outcome)
                return outcome
            }
            requestCancellation(target, target.normalCommandEpoch, publishFailure)
        }
        return request.await()
    }

    // Call with gate held. Admit the cancel before stopping jobs that can retire its epoch.
    private fun requestCancellation(
        target: MachineSession,
        epoch: Long,
        publishFailure: Boolean,
    ): Deferred<RealtimeOutcome> {
        val pending = admission as? JogAdmission.Cancelling
        if (pending?.target === target) {
            pending.publishFailure = pending.publishFailure || publishFailure
            return pending.result
        }

        val request = JogAdmission.Cancelling(target, publishFailure)
        transitionAdmission(AdmissionEvent.CancelStarted(request))
        val through = lastMove
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            val outcome = runCatching { target.jogCancel(epoch, cancelConfirmationTimeout) }
            synchronized(gate) {
                val reply = outcome.getOrNull()
                if (transitionAdmission(AdmissionEvent.CancelFinished(request, reply))) {
                    if (reply is RealtimeOutcome.Success) {
                        awaitingReply.removeAll { it <= through }
                        reportBoundary = maxOf(reportBoundary, reply.reportSequence)
                        updateActivity(confirmedCancel = true)
                    }
                    if (request.publishFailure && reply != null) error.value = ControllerActionException.from(reply)
                }
            }
            outcome.fold(request.result::complete, request.result::completeExceptionally)
        }
        stopJogging()
        return request.result
    }

    fun stopJogging() {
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
