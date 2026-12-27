package no.grblcommander.core.controller

import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import no.grblcommander.core.commands.CommandSource
import no.grblcommander.core.controller.ControllerActionException.Reason
import no.grblcommander.machine.firmware.FirmwareInfo
import no.grblcommander.machine.protocol.Axis
import no.grblcommander.machine.protocol.ControllerStatus
import no.grblcommander.machine.session.CommandAcknowledgment
import no.grblcommander.machine.session.CommandCorrelationException
import no.grblcommander.machine.session.CommunicationEvent
import no.grblcommander.machine.session.JogRequest
import no.grblcommander.machine.session.MachineSession
import no.grblcommander.machine.session.MachineSnapshot
import no.grblcommander.machine.session.RealtimeCommand
import no.grblcommander.machine.session.RealtimeOutcome

@OptIn(ExperimentalCoroutinesApi::class)
class JogHandlerTest {
    private class Session : MachineSession {
        override val state = MutableStateFlow(MachineSnapshot())
        override val firmwareInfo = FirmwareInfo.Report("grblHAL", null, emptySet(), null, listOf("X", "Y"))
        override val droppedCommunicationEvents = MutableStateFlow(0L)
        override val communication = emptyFlow<CommunicationEvent>()
        override val recentCommunication = emptyList<CommunicationEvent>()
        val moves = mutableListOf<JogRequest>()
        var cancels = 0
        var reply: CompletableDeferred<Unit>? = null
        private var pendingJog: Job? = null
        var afterReply: (() -> Unit)? = null
        var cancelReply: CompletableDeferred<Unit>? = null
        var onCancel: (() -> Unit)? = null
        var errorCode: Int? = null
        var cancelResult: RealtimeOutcome = RealtimeOutcome.Success(null, 0, 0)

        override suspend fun connect() = report()
        fun report(name: String = "Idle") {
            val current = state.value
            state.value = current.copy(
                connection = MachineSnapshot.Connection.CONNECTED,
                status = ControllerStatus(name, fields = emptyMap()),
                reportedAt = Instant.EPOCH,
                reportSequence = current.reportSequence + 1,
            )
        }

        override suspend fun jog(request: JogRequest, expectedEpoch: Long): CommandAcknowledgment {
            check(expectedEpoch == normalCommandEpoch)
            moves += request
            val job = currentCoroutineContext().job
            pendingJog = job
            try {
                reply?.await()
            } finally {
                if (pendingJog === job) pendingJog = null
            }
            val result = CommandAcknowledgment(errorCode, emptyList(), state.value.reportSequence)
            afterReply?.invoke()
            return result
        }

        override suspend fun jogCancel(expectedEpoch: Long, confirmationTimeout: Duration): RealtimeOutcome {
            assertEquals(1.seconds, confirmationTimeout)
            // Model abandon() running between the caller's epoch read and session admission.
            if (pendingJog?.isCancelled == true) {
                state.value = state.value.copy(commandEpoch = normalCommandEpoch + 1)
            }
            if (expectedEpoch != normalCommandEpoch) return RealtimeOutcome.Unavailable("Epoch mismatch")
            pendingJog = null
            cancels++
            onCancel?.invoke()
            cancelReply?.await()
            return cancelResult
        }

        override suspend fun sendRealtime(command: RealtimeCommand): RealtimeOutcome {
            check(command == RealtimeCommand.STATUS_QUERY || command == RealtimeCommand.FEED_HOLD)
            return RealtimeOutcome.Success(null, state.value.reportSequence, normalCommandEpoch)
        }

        override suspend fun reset(): RealtimeOutcome {
            state.value = state.value.copy(commandEpoch = normalCommandEpoch + 1)
            report("Idle")
            return RealtimeOutcome.Success(state.value.status, state.value.reportSequence, normalCommandEpoch)
        }
        override suspend fun queryStatus(): ControllerStatus = error("Unexpected status wait")
        override suspend fun executeLine(command: String): CommandAcknowledgment = error("Unexpected line")
        override suspend fun executeLine(
            command: String, expectedEpoch: Long, onUncertainWrite: () -> Unit, onSent: () -> Unit,
        ): CommandAcknowledgment {
            check(command.contains("M6"))
            onSent()
            return CommandAcknowledgment(null, emptyList(), state.value.reportSequence)
        }
        override fun close() {
            state.value = state.value.copy(connection = MachineSnapshot.Connection.CLOSED)
        }
        override suspend fun awaitClosed() = Unit
    }

    private fun scenario(block: suspend TestScope.(DefaultController, Session, JogHandler) -> Unit) = runTest {
        val controller = DefaultController(this, now = { Instant.EPOCH })
        val session = Session()
        try {
            controller.connect(session)
            val handler = DefaultJogHandler(backgroundScope, Any(), MutableStateFlow(session), testScheduler.timeSource)
            block(controller, session, handler)
        } finally {
            controller.close()
        }
    }

    @Test fun `handler follows session replacements even when submission precedes subscription`() = runTest {
        val first = Session().apply { report("Jog") }
        val sessions = MutableStateFlow<MachineSession?>(first)
        val handler = DefaultJogHandler(backgroundScope, Any(), sessions)
        runCurrent()
        assertTrue(handler.jogging.value)

        val replacement = Session().apply { report() }
        sessions.value = replacement
        handler.step()
        runCurrent()
        assertTrue(handler.jogging.value)
        replacement.report()
        runCurrent()
        assertFalse(handler.jogging.value)

        first.report("Jog")
        runCurrent()
        assertFalse(handler.jogging.value)
        replacement.report("Jog")
        runCurrent()
        assertTrue(handler.jogging.value)
        sessions.value = null
        runCurrent()
        assertFalse(handler.jogging.value)
    }

    @Test fun `activity follows observed motion and retires with the session`() = scenario { c, s, _ ->
        val activity = c.jogging.jogging
        assertFalse(activity.value)
        s.report("Jog")
        runCurrent()
        assertTrue(activity.value)
        s.report("Tool")
        runCurrent()
        assertFalse(activity.value)
        c.jogging.pulse(1)
        assertTrue(activity.value)
        c.disconnect()
        assertFalse(activity.value)
    }

    @Test fun `a short move needs a non Jog report strictly after ok or error`() = scenario { c, s, _ ->
        val jog = c.jogging
        for (code in listOf(null, 15)) {
            s.errorCode = code
            val reply = CompletableDeferred<Unit>()
            s.reply = reply
            jog.step()
            assertTrue(jog.jogging.value)
            s.report()
            runCurrent()
            assertTrue(jog.jogging.value)
            reply.complete(Unit)
            runCurrent()
            assertTrue(jog.jogging.value)
            s.report()
            runCurrent()
            assertFalse(jog.jogging.value)
        }
    }

    @Test fun `a report received after ok before jog returns counts`() = scenario { c, s, _ ->
        s.afterReply = { s.report() }
        c.jogging.step()
        runCurrent()
        assertFalse(c.jogging.jogging.value)
    }

    @Test fun `an earlier reply cannot retire a later pending move`() = scenario { c, s, _ ->
        val first = CompletableDeferred<Unit>()
        val second = CompletableDeferred<Unit>()
        s.reply = first
        c.jogging.step()
        s.reply = second
        c.jogging.step()
        first.complete(Unit)
        runCurrent()
        s.report()
        runCurrent()
        assertTrue(c.jogging.jogging.value)
        second.complete(Unit)
        runCurrent()
        s.report("Jog")
        runCurrent()
        assertTrue(c.jogging.jogging.value)
        s.report()
        runCurrent()
        assertFalse(c.jogging.jogging.value)
    }

    @Test fun `abandoning a jog cannot reuse Idle from before a failed cancel`() = scenario { c, s, _ ->
        val jog = c.jogging
        val cases = listOf(
            RealtimeOutcome.Unconfirmed("No confirmation") to false,
            RealtimeOutcome.Unavailable("Write failed") to true,
        )
        for ((outcome, resumeJogFirst) in cases) {
            val reply = CompletableDeferred<Unit>()
            val cancel = CompletableDeferred<Unit>()
            s.reply = reply
            s.cancelReply = cancel
            s.cancelResult = outcome
            val interrupted = CommandCorrelationException("Jog cancelled")
            s.onCancel = {
                if (resumeJogFirst) reply.completeExceptionally(interrupted)
                s.state.value = s.state.value.copy(
                    commandEpoch = s.normalCommandEpoch + 1,
                    normalCommandsSynchronized = false,
                )
            }
            jog.step()
            s.report("Idle")
            runCurrent()
            jog.jogCancel()
            runCurrent()
            assertTrue(jog.jogging.value, "Epoch change while cancel is pending")
            if (!resumeJogFirst) reply.completeExceptionally(interrupted)
            runCurrent()
            assertTrue(jog.jogging.value, "Abandoned line")
            cancel.complete(Unit)
            runCurrent()
            assertTrue(jog.jogging.value, outcome.toString())
            s.report("Idle")
            runCurrent()
            assertFalse(jog.jogging.value)
            s.state.value = s.state.value.copy(normalCommandsSynchronized = true)
        }
    }

    @Test fun `observed reset retires a pending jog without waiting for the line reply`() = scenario { c, s, _ ->
        val reply = CompletableDeferred<Unit>()
        s.reply = reply
        c.jogging.step()
        assertTrue(c.jogging.jogging.value)
        s.state.value = s.state.value.copy(resetInProgress = true, commandEpoch = s.normalCommandEpoch + 1)
        runCurrent()
        assertFalse(c.jogging.jogging.value)
        reply.completeExceptionally(CommandCorrelationException("Reset"))
        runCurrent()
        assertFalse(c.jogging.jogging.value)
    }

    @Test fun `confirmed cancel retires activity and discards steps that arrived while waiting`() = scenario { c, s, _ ->
        val jog = c.jogging
        val reply = CompletableDeferred<Unit>()
        s.reply = reply
        jog.step()
        s.cancelResult = RealtimeOutcome.Unconfirmed("Still jogging")
        jog.jogCancel()
        assertTrue(jog.jogging.value)
        s.cancelResult = RealtimeOutcome.Success(s.state.value.status, s.state.value.reportSequence, 0)
        jog.jogCancel()
        assertFalse(jog.jogging.value)
        s.reply = null
        jog.step()
        val cancel = CompletableDeferred<Unit>()
        s.cancelReply = cancel
        jog.jogCancel()
        val submitted = s.moves.size
        jog.step()
        cancel.complete(Unit)
        runCurrent()
        assertEquals(submitted, s.moves.size)
        assertFalse(jog.jogging.value)
        jog.step()
        assertEquals(submitted + 1, s.moves.size)
        assertTrue(jog.jogging.value)
        s.report()
        reply.complete(Unit)
        runCurrent()
        assertFalse(jog.jogging.value)
    }

    @Test fun `pulse inactivity drops input during cancellation and Idle cannot replace a pending reply`() = scenario { _, s, jog ->
        jog.stepLength = 0.1f
        val confirmation = CompletableDeferred<Unit>()
        s.cancelReply = confirmation
        repeat(3) { jog.pulse(1) }
        runCurrent()
        s.report("Jog")
        advanceTimeBy(51.milliseconds)
        runCurrent()
        assertEquals(1, s.cancels)
        val submitted = s.moves.toList()

        repeat(3) { jog.pulse(1) }
        s.state.value = s.state.value.copy(normalCommandsSynchronized = false)
        s.report()
        jog.pulse(1)
        s.cancelResult = RealtimeOutcome.Success(s.state.value.status, s.state.value.reportSequence, 0)
        confirmation.complete(Unit)
        runCurrent()
        repeat(3) { jog.pulse(1) }
        assertEquals(submitted, s.moves)

        // A late acknowledgment can restore correlation without another status report.
        s.state.value = s.state.value.copy(normalCommandsSynchronized = true)
        runCurrent()
        assertEquals(submitted, s.moves)
        jog.pulse(1)
        advanceTimeBy(250.milliseconds)
        assertEquals(listOf(0.1), s.moves.drop(submitted.size).map { it.distance })
        assertEquals(1, s.cancels)
    }

    @Test fun `unconfirmed cancel waits for a newer non Jog report before admitting fresh input`() = scenario { _, s, jog ->
        s.cancelResult = RealtimeOutcome.Unconfirmed("No confirmation")
        jog.jogCancel()
        runCurrent()
        jog.pulse(1)
        s.report("Jog")
        jog.pulse(1)
        assertTrue(s.moves.isEmpty())
        assertEquals("No confirmation", jog.failure.value?.message)

        s.report("Tool")
        jog.pulse(1)
        assertEquals(1, s.moves.size)
        assertNull(jog.failure.value)
    }

    @Test fun `Stop shares the pending inactivity cancel and can retry afterwards`() = scenario { _, s, jog ->
        val confirmation = CompletableDeferred<Unit>()
        s.cancelReply = confirmation
        jog.stepLength = 0.1f
        repeat(3) { jog.pulse(1) }
        runCurrent()
        advanceTimeBy(51.milliseconds)
        runCurrent()
        jog.jogCancel()
        runCurrent()
        assertEquals(1, s.cancels)

        s.cancelResult = RealtimeOutcome.Unconfirmed("No confirmation")
        confirmation.complete(Unit)
        runCurrent()
        assertEquals("No confirmation", jog.failure.value?.message)

        s.cancelResult = RealtimeOutcome.Success(s.state.value.status, s.state.value.reportSequence, 0)
        jog.jogCancel()
        runCurrent()
        assertEquals(2, s.cancels)
        assertNull(jog.failure.value)
    }

    @Test fun `realtime callers share one cancel and can stop waiting independently`() = scenario { controller, s, _ ->
        val confirmation = CompletableDeferred<Unit>()
        s.cancelReply = confirmation
        val first = async { controller.sendRealtime(RealtimeCommand.JOG_CANCEL) }
        val second = async { controller.sendRealtime(RealtimeCommand.JOG_CANCEL) }
        runCurrent()
        assertEquals(1, s.cancels)
        first.cancel()
        runCurrent()
        assertFalse(second.isCompleted)

        val outcome = RealtimeOutcome.Unconfirmed("No confirmation")
        s.cancelResult = outcome
        controller.jogging.jogCancel()
        confirmation.complete(Unit)
        assertEquals(outcome, second.await())
        assertEquals(1, s.cancels)
        assertEquals("No confirmation", controller.jogging.failure.value?.message)
    }

    @Test fun `a pending cancel from a retired session cannot block or report failure on the replacement`() = scenario { controller, s, _ ->
        val confirmation = CompletableDeferred<Unit>()
        s.cancelReply = confirmation
        val jog = controller.jogging
        jog.jogCancel()

        val replacement = Session()
        controller.connect(replacement)
        jog.pulse(1)
        assertEquals(1, replacement.moves.size)
        s.cancelResult = RealtimeOutcome.Unconfirmed("Retired cancellation")
        confirmation.complete(Unit)
        runCurrent()
        assertNull(jog.failure.value)
    }

    @Test fun `only the reported state determines availability`() = scenario { c, s, _ ->
        val jog = c.jogging
        for (name in listOf("Run", "Hold:0", "Alarm", "Door", "Check", "Home", "Sleep", "Unknown")) {
            s.report(name)
            assertFalse(jog.enabled, name)
            jog.step()
            assertEquals(Reason.NOT_SENT, jog.failure.value?.reason)
        }
        assertTrue(s.moves.isEmpty())
        for (name in listOf("Idle", "Jog", "Tool")) {
            s.report(name)
            s.state.value = s.state.value.copy(reportedAt = null, normalCommandsSynchronized = false)
            assertTrue(jog.enabled, name)
            jog.step(axis = Axis.Z)
            runCurrent()
        }
        assertEquals(3, s.moves.size)
        assertNull(c.activeOperation.value)
        c.disconnect()
        assertFalse(jog.enabled)
    }

    @Test fun `jog and cancel during a tool change leave the program active`() = scenario { c, s, _ ->
        val program = GCodeOperation(listOf("T1 M6"), CommandSource.Program("test.nc")) { Instant.EPOCH }
        c.run(program)
        runCurrent()
        assertEquals(1, program.progress.value.acknowledged)
        for (name in listOf("Tool", "Jog", "Tool")) {
            s.report(name)
            runCurrent()
            c.jogging.step()
            runCurrent()
            assertTrue(c.activeOperation.value === program)
        }
        assertEquals(3, s.moves.size)
        c.jogging.jogCancel()
        runCurrent()
        assertEquals(1, s.cancels)
        assertTrue(c.activeOperation.value === program)
        s.report()
        runCurrent()
        assertEquals(GCodeOperation.Phase.COMPLETED, program.progress.value.phase)
    }

    @Test fun `step forwards the selected extra axis to the session`() = scenario { c, s, _ ->
        c.jogging.step(-1f, Axis.A, 2f)
        runCurrent()
        assertEquals(listOf(JogRequest(Axis.A, -1.0, 2.0)), s.moves)
    }

    @Test fun `successive steps need no intervening status report`() = scenario { c, s, _ ->
        c.jogging.step(-0.1f, Axis.Y, 240f)
        c.jogging.step()
        runCurrent()
        assertEquals(listOf(JogRequest(Axis.Y, -0.1, 240.0), JogRequest(Axis.X, 0.01, 600.0)), s.moves)
        assertNull(c.activeOperation.value)
    }

    @Test fun `continuous jogging renews without Idle until realtime cancel`() = scenario { c, s, _ ->
        s.report("Tool")
        c.jogging.step(-1f, Axis.Y, continuous = true)
        advanceTimeBy(401)
        assertEquals(List(3) { JogRequest(Axis.Y, -2.0, 600.0) }, s.moves)
        c.sendRealtime(RealtimeCommand.JOG_CANCEL)
        advanceTimeBy(500)
        assertEquals(3, s.moves.size)
        assertEquals(1, s.cancels)
    }

    @Test fun `reset completed between segments requires a new jog request`() = scenario { c, s, _ ->
        c.jogging.step(continuous = true)
        runCurrent()
        assertEquals(1, s.moves.size)
        s.report("Jog")
        assertIs<RealtimeOutcome.Success>(c.sendRealtime(RealtimeCommand.SOFT_RESET))
        assertTrue(c.jogging.enabled)
        advanceTimeBy(1.seconds)
        assertEquals(1, s.moves.size)
        assertFalse(c.jogging.jogging.value)

        c.jogging.step(length = -1f)
        runCurrent()
        assertEquals(listOf(2.0, -1.0), s.moves.map { it.distance })
    }

    @Test fun `reset before pulse expiry retires the timer without cancelling the new epoch`() = scenario { c, s, jog ->
        jog.stepLength = 0.1f
        jog.pulse(1)
        advanceTimeBy(5.milliseconds)
        jog.pulse(1)
        assertEquals(listOf(0.1, 2.0), s.moves.map { it.distance })

        s.report("Jog")
        assertIs<RealtimeOutcome.Success>(c.sendRealtime(RealtimeCommand.SOFT_RESET))
        assertTrue(jog.enabled)
        advanceTimeBy(1.seconds)
        assertEquals(0, s.cancels)
        assertNull(jog.failure.value)

        jog.pulse(1)
        advanceTimeBy(5.milliseconds)
        jog.pulse(1)
        advanceTimeBy(1.seconds)
        assertEquals(listOf(0.1, 2.0, 0.1, 2.0), s.moves.map { it.distance })
        assertEquals(1, s.cancels)
    }

    @Test fun `five rapid steps submit five finite moves without renewal`() = scenario { _, s, jog ->
        val reply = CompletableDeferred<Unit>()
        s.reply = reply
        repeat(5) { jog.step(1f) }
        assertEquals(1, s.moves.size)
        jog.axis = Axis.Z
        jog.feedRate = 240f
        reply.complete(Unit)
        advanceTimeBy(1.seconds)
        assertEquals(List(5) { JogRequest(Axis.X, 1.0, 600.0) }, s.moves)
        assertEquals(0, s.cancels)
    }

    @Test fun `finite step overflow keeps only five waiting and expires old requests`() = scenario { _, s, jog ->
        val first = CompletableDeferred<Unit>()
        s.reply = first
        repeat(20) { jog.step(1f) }
        assertEquals(1, s.moves.size)
        first.complete(Unit)
        runCurrent()
        assertEquals(6, s.moves.size)

        val next = CompletableDeferred<Unit>()
        s.reply = next
        repeat(3) { jog.step(1f) }
        advanceTimeBy(200.milliseconds)
        jog.step(1f)
        next.complete(Unit)
        runCurrent()
        assertEquals(8, s.moves.size)
    }

    @Test fun `reversal and switching input discard unsent steps without sharing pulse cadence`() = scenario { _, s, jog ->
        val reply = CompletableDeferred<Unit>()
        s.reply = reply
        repeat(3) { jog.step(1f) }
        jog.step(-1f)
        reply.complete(Unit)
        runCurrent()
        assertEquals(listOf(1.0, -1.0), s.moves.map { it.distance })

        val next = CompletableDeferred<Unit>()
        s.reply = next
        jog.stepLength = 1f
        jog.pulse(1)
        repeat(3) { jog.step(1f) }
        jog.pulse(1)
        next.complete(Unit)
        advanceTimeBy(1.seconds)
        assertEquals(listOf(1.0, -1.0, 1.0, 1.0), s.moves.map { it.distance })
        assertEquals(0, s.cancels)
    }

    @Test fun `explicit cancel reaches the session before local cancellation can retire its epoch`() = scenario { c, s, _ ->
        val jog = c.jogging
        s.reply = CompletableDeferred()
        jog.step()
        jog.jogCancel()
        runCurrent()
        assertEquals(1, s.cancels)
        assertNull(jog.failure.value)

        jog.pulse(1)
        assertIs<RealtimeOutcome.Success>(c.sendRealtime(RealtimeCommand.JOG_CANCEL))
        runCurrent()
        jog.step(continuous = true)
        jog.jogCancel()
        runCurrent()
        assertEquals(3, s.moves.size)
        assertEquals(3, s.cancels)
        assertNull(jog.failure.value)
    }

    @Test fun `Stop discards queued button steps before cancel confirmation`() = scenario { _, s, jog ->
        val reply = CompletableDeferred<Unit>()
        val confirmation = CompletableDeferred<Unit>()
        s.reply = reply
        s.cancelReply = confirmation
        repeat(5) { jog.step(1f) }
        jog.jogCancel()
        reply.complete(Unit)
        runCurrent()
        assertEquals(1, s.moves.size)
        assertEquals(1, s.cancels)
        confirmation.complete(Unit)
        runCurrent()
        assertEquals(1, s.moves.size)
    }

    @Test fun `slow replies allow one active and at most five waiting incremental pulses`() = scenario { _, s, jog ->
        val reply = CompletableDeferred<Unit>()
        s.reply = reply
        repeat(20) {
            jog.pulse(1)
            advanceTimeBy(5.milliseconds)
        }
        assertEquals(1, s.moves.size)
        reply.complete(Unit)
        runCurrent()
        assertEquals(List(6) { 0.01 }, s.moves.map { it.distance })
        assertEquals(0, s.cancels)
    }

    @Test fun `old pulses expire while recent pulses still run`() = scenario { _, s, jog ->
        val reply = CompletableDeferred<Unit>()
        s.reply = reply
        jog.pulse(1)
        advanceTimeBy(10.milliseconds)
        jog.pulse(1)
        advanceTimeBy(200.milliseconds)
        jog.pulse(1)
        reply.complete(Unit)
        runCurrent()
        assertEquals(2, s.moves.size)
    }

    @Test fun `direction change discards buffered steps and serializes the new direction`() = scenario { _, s, jog ->
        val reply = CompletableDeferred<Unit>()
        s.reply = reply
        jog.pulse(1)
        advanceTimeBy(10.milliseconds)
        jog.pulse(1)
        jog.pulse(-1)
        assertEquals(1, s.moves.size)
        reply.complete(Unit)
        runCurrent()
        assertEquals(listOf(0.01, -0.01), s.moves.map { it.distance })
    }

    @Test fun `cancel and reset discard buffered pulses`() = scenario { _, s, jog ->
        for (reset in listOf(false, true)) {
            val reply = CompletableDeferred<Unit>()
            s.reply = reply
            val before = s.moves.size
            jog.pulse(1)
            runCurrent()
            advanceTimeBy(10.milliseconds)
            jog.pulse(1)
            if (reset) s.reset() else jog.jogCancel()
            reply.complete(Unit)
            runCurrent()
            assertEquals(before + 1, s.moves.size)
        }
    }

    @Test fun `rejected X step discards queued Y steps and reports the rejection`() = scenario { _, s, jog ->
        val reply = CompletableDeferred<Unit>()
        s.reply = reply
        s.errorCode = 15
        s.afterReply = { s.errorCode = null }
        jog.step(1f, Axis.X)
        jog.step(1f, Axis.Y)
        reply.complete(Unit)
        runCurrent()
        assertEquals(listOf(Axis.X), s.moves.map { it.axis })
        assertEquals(Reason.REJECTED, jog.failure.value?.reason)
        assertEquals("error:15", jog.failure.value?.message)

        jog.step(1f, Axis.Y)
        runCurrent()
        assertEquals(listOf(Axis.X, Axis.Y), s.moves.map { it.axis })
        assertNull(jog.failure.value)
    }

    @Test fun `late rejection cannot discard a step queued after reset`() = scenario { _, s, jog ->
        val reply = CompletableDeferred<Unit>()
        s.reply = reply
        s.errorCode = 15
        s.afterReply = { s.errorCode = null }
        jog.step(1f, Axis.X)
        s.reset()
        jog.step(1f, Axis.Y)
        reply.complete(Unit)
        runCurrent()
        assertEquals(listOf(Axis.X, Axis.Y), s.moves.map { it.axis })
        assertNull(jog.failure.value)
    }

    @Test fun `rejection discards pending pulses and a new tick can start again`() = scenario { _, s, jog ->
        val reply = CompletableDeferred<Unit>()
        s.reply = reply
        s.errorCode = 20
        jog.pulse(1)
        advanceTimeBy(10.milliseconds)
        jog.pulse(1)
        reply.complete(Unit)
        runCurrent()
        assertEquals(1, s.moves.size)
        assertEquals(Reason.REJECTED, jog.failure.value?.reason)
        s.errorCode = null
        jog.pulse(1)
        runCurrent()
        assertEquals(listOf(0.01, 0.01), s.moves.map { it.distance })
        assertNull(jog.failure.value)
    }

    @Test fun `immediate rejection of continuous pulses survives the inactivity deadline without cancel`() = scenario { _, s, jog ->
        jog.stepLength = 0.1f
        jog.pulse(1)
        advanceTimeBy(5.milliseconds)
        s.errorCode = 15
        jog.pulse(1)
        advanceTimeBy(1.seconds)
        assertEquals(listOf(0.1, 2.0), s.moves.map { it.distance })
        assertEquals(0, s.cancels)
        assertEquals(Reason.REJECTED, jog.failure.value?.reason)
    }

    @Test fun `pulses restart after a delayed rejection before the old deadline`() = scenario { _, s, jog ->
        jog.stepLength = 0.1f
        jog.pulse(1)
        advanceTimeBy(5.milliseconds)
        val reply = CompletableDeferred<Unit>()
        s.reply = reply
        jog.pulse(1)
        advanceTimeBy(10.milliseconds)
        s.errorCode = 15
        reply.complete(Unit)
        runCurrent()
        assertEquals(Reason.REJECTED, jog.failure.value?.reason)

        s.errorCode = null
        jog.pulse(1)
        advanceTimeBy(5.milliseconds)
        jog.pulse(1)
        advanceTimeBy(40.milliseconds)
        assertEquals(listOf(0.1, 2.0, 0.1, 2.0), s.moves.map { it.distance })
        assertNull(jog.failure.value)
        assertEquals(0, s.cancels)
        advanceTimeBy(20.milliseconds)
        assertEquals(1, s.cancels)
    }

    @Test fun `deadline expires without another pulse even during a slow reply`() = scenario { _, s, jog ->
        s.reply = CompletableDeferred()
        for ((step, feed, timeout) in listOf(Triple(0.1f, 600f, 50L), Triple(1f, 1200f, 100L), Triple(10f, 600f, 200L))) {
            val previous = s.cancels
            jog.stepLength = step
            jog.feedRate = feed
            jog.pulse(-1)
            runCurrent()
            advanceTimeBy(5)
            jog.pulse(-1)
            advanceTimeBy(timeout - 1)
            runCurrent()
            assertEquals(previous, s.cancels)
            advanceTimeBy(1)
            runCurrent()
            assertEquals(previous + 1, s.cancels)
            assertEquals((previous + 1) * 2, s.moves.size)
            s.reply?.complete(Unit)
            s.reply = CompletableDeferred()
            s.report()
            runCurrent()
        }
    }

    @Test fun `new pulses renew the deadline and invalid input cannot extend it`() = scenario { _, s, jog ->
        jog.stepLength = 0.1f
        jog.pulse(1)
        advanceTimeBy(10)
        jog.pulse(1)
        advanceTimeBy(40)
        jog.pulse(1)
        advanceTimeBy(40)
        assertFailsWith<IllegalArgumentException> { jog.pulse(0) }
        assertFailsWith<IllegalArgumentException> { jog.pulse(2) }
        advanceTimeBy(9)
        runCurrent()
        assertEquals(0, s.cancels)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(1, s.cancels)
        assertEquals(2, s.moves.size)
    }

    @Test fun `pulses keep jogging across multiple deadlines until the last pulse expires`() = scenario { _, s, jog ->
        jog.stepLength = 0.1f
        jog.pulse(1)
        advanceTimeBy(5)
        jog.pulse(1)
        repeat(6) {
            advanceTimeBy(40)
            jog.pulse(1)
        }
        advanceTimeBy(49)
        runCurrent()
        assertEquals(0, s.cancels)
        assertEquals(listOf(0.1, 2.0, 2.0), s.moves.map { it.distance })
        advanceTimeBy(1)
        runCurrent()
        assertEquals(1, s.cancels)
        advanceTimeBy(500)
        assertEquals(1, s.cancels)
        assertEquals(3, s.moves.size)
    }

    @Test fun `reversal stops without replay and a stale timer cannot stop the next motion`() = scenario { _, s, jog ->
        jog.stepLength = 0.1f
        repeat(20) { jog.pulse(1) }
        runCurrent()
        jog.pulse(-1)
        runCurrent()
        assertEquals(1, s.cancels)
        s.report()
        jog.pulse(-1)
        runCurrent()
        advanceTimeBy(300)
        assertEquals(1, s.cancels)
        assertEquals(listOf(0.1, 2.0, -0.1), s.moves.map { it.distance })
    }

    @Test fun `rejection and unconfirmed cancellation are observable`() = scenario { _, s, jog ->
        s.errorCode = 20
        jog.step()
        runCurrent()
        assertEquals(Reason.REJECTED, jog.failure.value?.reason)
        s.errorCode = null
        s.cancelResult = RealtimeOutcome.Unconfirmed("Still jogging")
        jog.step()
        runCurrent()
        jog.jogCancel()
        runCurrent()
        assertEquals(Reason.UNCONFIRMED, jog.failure.value?.reason)
    }

    @Test fun `explicit cancel reaches the session without a tracked jog or a Jog report`() = scenario { c, s, _ ->
        c.jogging.jogCancel()
        runCurrent()
        assertEquals(1, s.cancels)
        assertIs<RealtimeOutcome.Success>(c.sendRealtime(RealtimeCommand.JOG_CANCEL))
        assertEquals(2, s.cancels)
        assertTrue(s.moves.isEmpty())
    }

    @Test fun `a retired session cannot clear a replacement jog`() = scenario { controller, s, _ ->
        val reply = CompletableDeferred<Unit>()
        s.reply = reply
        controller.jogging.step()
        assertTrue(controller.jogging.jogging.value)
        val replacement = Session()
        controller.connect(replacement)
        assertFalse(controller.jogging.jogging.value)
        controller.jogging.step()
        assertEquals(1, replacement.moves.size)
        s.report()
        reply.complete(Unit)
        runCurrent()
        assertTrue(controller.jogging.jogging.value)
        replacement.report()
        runCurrent()
        assertFalse(controller.jogging.jogging.value)
    }

    @Test fun `session replacement retires continuous motion without replay`() = scenario { controller, s, _ ->
        controller.jogging.step(continuous = true)
        runCurrent()
        val replacement = Session()
        controller.connect(replacement)
        s.report()
        advanceTimeBy(500)
        assertNull(controller.activeOperation.value)
        assertTrue(replacement.moves.isEmpty())
        assertEquals(0, replacement.cancels)
    }
}
