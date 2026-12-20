package no.grblcommander.core.controller

import java.time.Instant
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeMark
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.supervisorScope
import no.grblcommander.core.STATUS_POLL_INTERVAL
import no.grblcommander.core.controller.ControllerActionException.Reason
import no.grblcommander.machine.protocol.ControllerStateType
import no.grblcommander.machine.session.JogRequest
import no.grblcommander.machine.session.MachineSession
import no.grblcommander.machine.session.MachineSnapshot
import no.grblcommander.machine.session.RealtimeOutcome

private val segmentDuration = 200.milliseconds

/** One reservation from initial admission through the last observed Idle or cancellation. */
internal class JogOperation(
    val request: JogRequest,
    private val continuous: Boolean,
    val fromPulses: Boolean,
    initialDeadline: Duration?,
    private val origin: TimeMark,
    private val now: () -> Instant,
    private val stopped: (ControllerActionException?) -> Unit,
) : Operation() {
    val deadline = MutableStateFlow(initialDeadline)
    private val stop = CompletableDeferred<Unit>()
    private val cancellation = CompletableDeferred<RealtimeOutcome>()
    val stopping get() = stop.isCompleted
    override val needsFreshReportAfterRetirement get() = stopping

    override fun canStart(snapshot: MachineSnapshot) = snapshot.usable() && snapshot.inState(ControllerStateType.IDLE)

    fun renew(arrival: Duration, next: Duration) {
        val previous = deadline.value
        if (previous != null && arrival >= previous) cancelJog() else deadline.value = next
    }

    fun cancelJog() {
        stop.complete(Unit)
    }

    suspend fun cancelAndAwait(): RealtimeOutcome {
        cancelJog()
        return cancellation.await()
    }

    override fun retired(cause: Throwable?) {
        cancellation.complete(RealtimeOutcome.Unavailable("Jog retired before cancellation"))
    }

    override fun requestHold(sequence: Long) = cancelJog()

    private fun expired() = deadline.value?.let { origin.elapsedNow() >= it } == true

    private fun segment(): JogRequest {
        if (!continuous && deadline.value == null) return request
        val distance = request.feedMmPerMinute * segmentDuration.inWholeMilliseconds / 60_000.0
        return request.copy(distanceMm = Math.copySign(distance, request.distanceMm))
    }

    override suspend fun execute(scope: CoroutineScope, session: MachineSession, epoch: Long) {
        val timer = scope.launch {
            deadline.collectLatest { limit ->
                if (limit != null) {
                    delay(limit - origin.elapsedNow())
                    if (deadline.value == limit) cancelJog()
                }
            }
        }
        val monitor = scope.launch {
            while (!stopping) {
                val snapshot = session.state.value
                if (!snapshot.usable() || !snapshot.isFresh(now) || session.normalCommandEpoch != epoch ||
                    !snapshot.inState(ControllerStateType.IDLE, ControllerStateType.JOG)
                ) {
                    cancelJog()
                    break
                }
                delay(STATUS_POLL_INTERVAL)
            }
        }
        try {
            do {
                currentCoroutineContext().ensureActive()
                if (stopping || expired()) {
                    cancelAtSession(session, epoch)
                    return
                }
                val snapshot = session.state.value
                if (!canStart(snapshot) || !snapshot.isFresh(now) || session.normalCommandEpoch != epoch ||
                    request.axis.name !in session.firmwareInfo.axes
                ) throw ControllerActionException(Reason.NOT_SENT, "Jog unavailable for axis ${request.axis}")
                if (!move(session, epoch)) return
            } while (continuous || deadline.value != null)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: ControllerActionException) {
            stopped(failure)
        } catch (failure: Exception) {
            stopped(ControllerActionException(Reason.UNCONFIRMED, failure.message ?: "Jog interrupted", failure))
        } finally {
            timer.cancel()
            monitor.cancel()
        }
    }

    private suspend fun cancelAtSession(session: MachineSession, epoch: Long) {
        val result = session.jogCancel(epoch)
        cancellation.complete(result)
        stopped(ControllerActionException.from(result))
    }

    /** Keep the session's pending jog alive until jogCancel has invalidated it. */
    private suspend fun move(session: MachineSession, epoch: Long): Boolean = supervisorScope {
        val completed = async(start = CoroutineStart.UNDISPATCHED) {
            val reply = session.jog(segment(), epoch)
            if (!reply.accepted) throw ControllerActionException(Reason.REJECTED, "error:${reply.errorCode}")
            val boundary = reply.reportSequence ?: session.state.value.reportSequence
            session.state.first { it.reportSequence > boundary && it.inState(ControllerStateType.IDLE) }
        }
        try {
            select {
                stop.onAwait {
                    cancelAtSession(session, epoch)
                    false
                }
                completed.onAwait { true }
            }
        } finally {
            completed.cancel()
        }
    }
}
