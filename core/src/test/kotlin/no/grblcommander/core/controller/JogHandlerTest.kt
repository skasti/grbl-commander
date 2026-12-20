package no.grblcommander.core.controller

import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import no.grblcommander.core.controller.ControllerActionException.Reason
import no.grblcommander.machine.firmware.FirmwareInfo
import no.grblcommander.machine.protocol.ControllerStatus
import no.grblcommander.machine.session.CommandAcknowledgment
import no.grblcommander.machine.session.CommunicationEvent
import no.grblcommander.machine.session.JogRequest
import no.grblcommander.machine.session.JogRequest.Axis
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
        var errorCode: Int? = null
        var cancelResult: RealtimeOutcome = RealtimeOutcome.Success(null, 0, 0)

        override suspend fun connect() = report()
        fun report(name: String = "Idle") {
            val current = state.value
            state.value = current.copy(
                connection = MachineSnapshot.Connection.CONNECTED,
                status = ControllerStatus(name, null, null, null, emptyMap()),
                reportedAt = Instant.EPOCH,
                reportSequence = current.reportSequence + 1,
            )
        }

        override suspend fun jog(request: JogRequest, expectedEpoch: Long): CommandAcknowledgment {
            check(expectedEpoch == normalCommandEpoch)
            moves += request
            reply?.await()
            return CommandAcknowledgment(errorCode, emptyList(), state.value.reportSequence)
        }

        override suspend fun jogCancel(expectedEpoch: Long): RealtimeOutcome {
            cancels++
            return cancelResult
        }

        override suspend fun sendRealtime(command: RealtimeCommand): RealtimeOutcome {
            check(command == RealtimeCommand.STATUS_QUERY || command == RealtimeCommand.FEED_HOLD)
            return RealtimeOutcome.Success(null, state.value.reportSequence, normalCommandEpoch)
        }

        override suspend fun reset(): RealtimeOutcome = error("Unexpected reset")
        override suspend fun queryStatus(): ControllerStatus = error("Unexpected status wait")
        override suspend fun executeLine(command: String): CommandAcknowledgment = error("Unexpected line")
        override suspend fun executeLine(
            command: String, expectedEpoch: Long, onUncertainWrite: () -> Unit, onSent: () -> Unit,
        ): CommandAcknowledgment = error("Unexpected line")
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
            val handler = DefaultJogHandler(controller, Any(), { Instant.EPOCH }, this, testScheduler.timeSource)
            block(controller, session, handler)
        } finally {
            controller.close()
        }
    }

    @Test fun `overrides apply to one step and ok alone keeps the reservation`() = scenario { controller, s, _ ->
        val jog = controller.jogging
        jog.step(-0.1f, Axis.Y, 240f)
        runCurrent()
        assertEquals(JogRequest(Axis.Y, -0.1, 240.0), s.moves.single())
        assertNotNull(controller.activeOperation.value)
        assertFailsWith<IllegalStateException> { controller.executeLine("G0") }
        s.report("Jog")
        runCurrent()
        assertNotNull(controller.activeOperation.value)
        s.report()
        runCurrent()
        assertNull(controller.activeOperation.value)
        jog.step()
        runCurrent()
        assertEquals(JogRequest(Axis.X, 0.001, 600.0), s.moves.last())
    }

    @Test fun `explicit continuous motion renews only after fresh Idle and needs no pulses`() = scenario { c, s, jog ->
        jog.step(-1f, Axis.Y, continuous = true)
        runCurrent()
        advanceTimeBy(600)
        assertEquals(JogRequest(Axis.Y, -2.0, 600.0), s.moves.single())
        s.report()
        runCurrent()
        assertEquals(2, s.moves.size)
        jog.jogCancel()
        jog.jogCancel()
        runCurrent()
        assertEquals(1, s.cancels)
        assertNull(c.activeOperation.value)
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
            assertEquals(previous + 1, s.moves.size)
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
        assertEquals(1, s.moves.size)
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
        assertEquals(listOf(2.0, -0.1), s.moves.map { it.distanceMm })
    }

    @Test fun `missing reply blocks admission after successful cancel and late reply cannot override Jog`() =
        scenario { _, s, jog ->
            s.reply = CompletableDeferred()
            jog.step()
            runCurrent()
            jog.jogCancel()
            runCurrent()
            s.report()
            s.state.value = s.state.value.copy(normalCommandsSynchronized = false)
            jog.step()
            assertEquals(Reason.NOT_SENT, jog.failure.value?.reason)
            s.report("Jog")
            s.state.value = s.state.value.copy(normalCommandsSynchronized = true)
            jog.step()
            assertEquals(Reason.NOT_SENT, jog.failure.value?.reason)
            s.report()
            runCurrent()
            assertEquals(1, s.moves.size)
        }

    @Test fun `axis freshness alarm and reset checks reject without writing`() = scenario { _, s, jog ->
        jog.step(axis = Axis.Z)
        runCurrent()
        assertEquals(Reason.NOT_SENT, jog.failure.value?.reason)
        s.state.value = s.state.value.copy(reportedAt = Instant.EPOCH.minusSeconds(4))
        jog.step()
        s.report("Alarm")
        jog.step()
        s.report()
        s.state.value = s.state.value.copy(resetInProgress = true)
        jog.step()
        runCurrent()
        assertTrue(s.moves.isEmpty())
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

    @Test fun `saturated pulses change cadence without queuing steps or double counting the transition`() =
        scenario { _, s, jog ->
            jog.axis = Axis.Y
            jog.stepLength = 0.1f
            jog.feedRate = 300f
            jog.pulse(-1)
            runCurrent()
            advanceTimeBy(20)
            jog.pulse(-1)
            repeat(50) { jog.pulse(-1) }
            runCurrent()
            assertEquals(JogRequest(Axis.Y, -0.1, 300.0), s.moves.single())
            s.report()
            runCurrent()
            assertEquals(listOf(-0.1, -1.0), s.moves.map { it.distanceMm })
            advanceTimeBy(51)
            s.report()
            runCurrent()
            assertEquals(1, s.cancels)
            assertEquals(2, s.moves.size)
        }

    @Test fun `Feed Hold ends renewal and disconnect retires an unanswered jog`() = scenario { c, s, _ ->
        c.jogging.step(continuous = true)
        runCurrent()
        c.sendRealtime(RealtimeCommand.FEED_HOLD)
        runCurrent()
        assertEquals(1, s.cancels)
        s.report()
        runCurrent()
        assertEquals(1, s.moves.size)
        s.reply = CompletableDeferred()
        c.jogging.step(continuous = true)
        runCurrent()
        assertEquals(2, s.moves.size)
        c.disconnect()
        assertNull(c.activeOperation.value)
        advanceTimeBy(500)
        assertEquals(2, s.moves.size)
    }

    @Test fun `explicit cancel reaches the session without a tracked jog or a Jog report`() = scenario { c, s, _ ->
        c.jogging.jogCancel()
        runCurrent()
        assertEquals(1, s.cancels)
        assertIs<RealtimeOutcome.Success>(c.sendRealtime(RealtimeCommand.JOG_CANCEL))
        assertEquals(2, s.cancels)
        assertTrue(s.moves.isEmpty())
    }

    @Test fun `generic cancel stops renewal once`() = scenario { c, s, _ ->
        c.jogging.step(continuous = true)
        runCurrent()
        assertIs<RealtimeOutcome.Success>(c.sendRealtime(RealtimeCommand.JOG_CANCEL))
        s.report()
        advanceTimeBy(500)
        assertEquals(1, s.moves.size)
        assertEquals(1, s.cancels)
    }

    @Test fun `cancellation before initial dispatch sends cancel but no move`() = scenario { c, s, jog ->
        jog.step(continuous = true)
        jog.jogCancel()
        runCurrent()
        assertTrue(s.moves.isEmpty())
        assertEquals(1, s.cancels)
        assertNull(c.activeOperation.value)
    }

    @Test fun `reset between reservation and dispatch prevents stale motion`() = scenario { c, s, jog ->
        jog.step(continuous = true)
        s.state.value = s.state.value.copy(commandEpoch = 1)
        runCurrent()
        assertTrue(s.moves.isEmpty())
        assertNull(c.activeOperation.value)
        assertEquals(Reason.NOT_SENT, jog.failure.value?.reason)
    }

    @Test fun `conflicting operation rejects the jog and retains ownership`() = scenario { c, s, jog ->
        val release = CompletableDeferred<Unit>()
        val work = WorkflowOperation<Unit> { _, _, _ -> release.await() }
        c.run(work)
        jog.step()
        jog.jogCancel()
        runCurrent()
        assertEquals(Reason.NOT_SENT, jog.failure.value?.reason)
        assertTrue(c.activeOperation.value === work)
        assertTrue(s.moves.isEmpty())
        assertEquals(0, s.cancels)
        release.complete(Unit)
    }

    @Test fun `session replacement retires continuous motion without replay`() = scenario { controller, s, jog ->
        jog.step(continuous = true)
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
