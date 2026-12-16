package no.grblcommander.core.controller

import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import no.grblcommander.core.CORE_TEST_TIMEOUT
import no.grblcommander.core.commands.CommandSource
import no.grblcommander.core.connection.ConnectionTestTransport
import no.grblcommander.machine.session.GrblMachineSession
import no.grblcommander.machine.session.RealtimeCommand
import no.grblcommander.machine.session.RealtimeOutcome

class StopTest {
    private fun scenario(
        status: String = "<Idle|FW:grblHAL>",
        onToolChange: ((String?, Deferred<RealtimeOutcome>) -> Unit)? = null,
        block: suspend CoroutineScope.(DefaultController, ConnectionTestTransport) -> Unit,
    ) = runBlocking {
        withTimeout(CORE_TEST_TIMEOUT) {
            val transport = ConnectionTestTransport().apply { statusReport = status }
            val session = GrblMachineSession(transport, this, handshakeTimeout = 1.seconds)
            val controller = DefaultController(this, onToolChange = onToolChange)
            try {
                controller.connect(session)
                block(controller, transport)
            } finally {
                controller.close()
            }
        }
    }

    @Test fun enteringToolNotifiesTheAppBeforeAcknowledgingOnce() {
        val operation = GCodeOperation(listOf("T1 M6 ;flat end mill", "G21"), CommandSource.Program("tools.nc"))
        var calls = 0
        lateinit var acknowledgment: Deferred<RealtimeOutcome>
        scenario(onToolChange = { tool, ack ->
            assertEquals("T1 — flat end mill", tool)
            assertFalse(ack.isCompleted)
            calls++
            acknowledgment = ack
        }) { controller, transport ->
            transport.autoStatus = false
            controller.run(operation)
            assertEquals("N1 T1 M6 ;flat end mill\n", transport.nextNonStatusWrite())
            transport.emit("ok\n")
            assertEquals("N2 G21\n", transport.nextNonStatusWrite())
            assertEquals(0, calls)
            transport.onWrite = { if (it.single().code == 0xA3) assertEquals(1, calls) }
            transport.emit("<Tool|T:0>\n")
            assertEquals(0xA3, transport.nextNonStatusWrite().single().code)
            assertIs<RealtimeOutcome.Success>(acknowledgment.await())
            val first = controller.state.value.reportSequence
            transport.emit("<Tool>\n")
            controller.state.first { it.reportSequence > first }
            assertIs<RealtimeOutcome.Success>(controller.sendRealtime(RealtimeCommand.CYCLE_START))
            assertEquals("~", transport.nextNonStatusWrite())
            transport.onWrite = null
            transport.emit("<Run>\nok\n")
            operation.progress.first { it.acknowledged == 2 }
            transport.emit("<Idle>\n")
            operation.awaitFinished()
            assertEquals(GCodeOperation.Phase.COMPLETED, operation.progress.value.phase)
            assertEquals(1, calls)
            assertTrue(transport.drainWrites().all { it == "?" })
        }
    }

    @Test fun toolChangeCanBeAbortedWithoutAnOperation() = scenario(
        onToolChange = { tool, _ -> assertNull(tool) },
    ) { controller, transport ->
        transport.autoStatus = false
        assertIs<RealtimeOutcome.Unavailable>(controller.stop())
        transport.emit("<Tool|FW:grblHAL>\n")
        assertEquals(0xA3, transport.nextNonStatusWrite().single().code)
        assertNull(controller.activeOperation.value)
        val stop = async { controller.stop() }
        assertEquals("\u0019", transport.nextNonStatusWrite())
        transport.emit("[MSG:Stop]\n<Idle>\n")
        assertIs<RealtimeOutcome.Success>(stop.await())
    }

    @Test fun toolChangeCanResumeDuringAManualCommand() = scenario(
        onToolChange = { tool, _ -> assertNull(tool) },
    ) { controller, transport ->
        transport.autoStatus = false
        val command = async { controller.executeLine("M6") }
        assertEquals("M6\n", transport.nextNonStatusWrite())
        transport.emit("<Tool>\n")
        assertEquals(0xA3, transport.nextNonStatusWrite().single().code)
        assertIs<RealtimeOutcome.Success>(controller.sendRealtime(RealtimeCommand.CYCLE_START))
        assertEquals("~", transport.nextNonStatusWrite())
        transport.emit("ok\n<Idle>\n")
        assertTrue(command.await().accepted)
    }

    @Test fun confirmedStopResumesOrdinaryCommandsWithoutResetAndIgnoresOldAck() = scenario { controller, transport ->
        val operation = GCodeOperation(listOf("G1 X1", "G1 X2", "G1 X3"), CommandSource.MDI, bufferCapacity = 1)
        controller.run(operation)
        assertEquals("N1 G1 X1\n", transport.nextNonStatusWrite())

        transport.autoStatus = false
        val stop = async { controller.stop(operation) }
        assertEquals("\u0019", transport.nextNonStatusWrite())
        transport.emit("ok\n[old reply drained]\n[MSG:Stop]\n")
        controller.state.first { it.lastMessage == "[MSG:Stop]" }
        assertFalse(stop.isCompleted)
        transport.emit("<Door:0|FW:grblHAL>\n")
        val outcome = assertIs<RealtimeOutcome.Success>(stop.await())
        assertEquals("Door:0", outcome.status?.executionState)
        val observed = controller.state.first { it.normalCommandsSynchronized && it.status == outcome.status }
        assertEquals(observed.reportSequence, outcome.reportSequence)
        assertEquals(observed.commandEpoch, outcome.epoch)
        operation.awaitFinished()
        assertNull(controller.activeOperation.value)
        assertEquals(GCodeOperation.Phase.INTERRUPTED, operation.progress.value.phase)
        assertTrue(transport.drainWrites().all { it == "?" })
        val next = GCodeOperation(listOf("G4 P0"), CommandSource.MDI)
        assertFailsWith<IllegalStateException> { controller.run(next) }

        transport.statusReport = "<Idle|FW:grblHAL>"
        transport.emit("<Idle|FW:grblHAL>\n")
        controller.state.first { it.status?.executionState == "Idle" }
        controller.run(next)
        assertEquals("N1 G4 P0\n", transport.nextNonStatusWrite())
        assertIs<RealtimeOutcome.Unavailable>(controller.stop(operation))
        assertTrue(transport.drainWrites().all { it == "?" })
    }

    @Test fun messageOutsideAStopAttemptDoesNotInterruptTheCommand() = scenario { controller, transport ->
        val operation = GCodeOperation(listOf("(MSG,Stop)", "G4 P0"), CommandSource.MDI)
        controller.run(operation)
        assertEquals("(MSG,Stop)\n", transport.nextNonStatusWrite())
        transport.emit("[MSG:Stop]\nok\n")
        assertEquals("N1 G4 P0\n", transport.nextNonStatusWrite())
        assertSame(operation, controller.activeOperation.value)
        assertFalse(controller.state.value.resetRequired)
    }

    @Test fun confirmedStopWithNoNewStatusDoesNotRequireReset() = scenario { controller, transport ->
        val operation = GCodeOperation(listOf("G4 P0"), CommandSource.MDI)
        controller.run(operation)
        assertEquals("N1 G4 P0\n", transport.nextNonStatusWrite())
        transport.autoStatus = false
        val epochBeforeStop = controller.state.value.commandEpoch
        transport.onWrite = { if (it == "\u0019") transport.emit("[MSG:Stop]\n") }
        val outcome = assertIs<RealtimeOutcome.Success>(controller.stop(operation))
        assertNull(outcome.status)
        assertTrue(outcome.epoch > epochBeforeStop)
        assertEquals("\u0019", transport.nextNonStatusWrite())
        operation.awaitFinished()
        val observed = controller.state.first { it.status == null && it.normalCommandsSynchronized }
        assertEquals(observed.reportSequence, outcome.reportSequence)
        val next = GCodeOperation(listOf("G4 P0"), CommandSource.MDI)
        assertFailsWith<IllegalStateException> { controller.run(next) }
        transport.emit("<Idle|FW:grblHAL>\n")
        controller.state.first { it.status?.executionState == "Idle" }
        controller.run(next)
        assertEquals("N1 G4 P0\n", transport.nextNonStatusWrite())
    }

    @Test fun idleWithoutStopFeedbackCannotReopenAdmission() = scenario { controller, transport ->
        val operation = GCodeOperation(listOf("G4 P0"), CommandSource.MDI)
        controller.run(operation)
        assertEquals("N1 G4 P0\n", transport.nextNonStatusWrite())
        assertIs<RealtimeOutcome.Unconfirmed>(controller.stop(operation))
        assertEquals("\u0019", transport.nextNonStatusWrite())
        assertFailsWith<IllegalStateException> { controller.executeLine("G4 P0") }
    }

    @Test fun unconfirmedStopRestrictionBelongsToTheRetiredSession() = scenario { controller, transport ->
        val operation = GCodeOperation(listOf("G4 P0"), CommandSource.MDI)
        controller.run(operation)
        assertEquals("N1 G4 P0\n", transport.nextNonStatusWrite())
        assertIs<RealtimeOutcome.Unconfirmed>(controller.stop(operation))
        assertEquals("\u0019", transport.nextNonStatusWrite())
        controller.state.first { it.resetRequired }

        val replacement = ConnectionTestTransport()
        controller.connect(GrblMachineSession(replacement, this))
        controller.run(GCodeOperation(listOf("G4 P0"), CommandSource.MDI))
        assertEquals("N1 G4 P0\n", replacement.nextNonStatusWrite())
    }

    @Test fun unidentifiedFirmwareReceivesNoStopByte() = scenario("<Idle>") { controller, transport ->
        val operation = GCodeOperation(listOf("G4 P0"), CommandSource.MDI)
        controller.run(operation)
        assertEquals("N1 G4 P0\n", transport.nextNonStatusWrite())
        assertIs<RealtimeOutcome.Unavailable>(controller.stop(operation))
        assertTrue(transport.drainWrites().all { it == "?" })
        assertSame(operation, controller.activeOperation.value)
        assertFalse(controller.state.value.resetRequired)
    }

    @Test fun homingDoesNotReceiveFirmwareStop() = scenario { controller, transport ->
        val operation = GCodeOperation(listOf("\$H"), CommandSource.MDI)
        controller.run(operation)
        assertEquals("\$H\n", transport.nextNonStatusWrite())
        transport.autoStatus = false
        transport.emit("<Home|FW:grblHAL>\n")
        controller.state.first { it.status?.executionState == "Home" }
        assertIs<RealtimeOutcome.Unavailable>(controller.stop(operation))
        assertTrue(transport.drainWrites().all { it == "?" })
    }

    @Test fun uncertainStopWriteIsNeverRetried() = scenario { controller, transport ->
        val operation = GCodeOperation(listOf("G4 P0"), CommandSource.MDI)
        controller.run(operation)
        assertEquals("N1 G4 P0\n", transport.nextNonStatusWrite())
        transport.onWrite = { if (it == "\u0019") throw IOException("transport write outcome unknown") }
        assertIs<RealtimeOutcome.Unconfirmed>(controller.stop(operation))
        assertEquals("\u0019", transport.nextNonStatusWrite())
        assertTrue(transport.drainWrites().all { it == "?" })
        assertFailsWith<IllegalStateException> { controller.executeLine("G4 P0") }
    }

    @Test fun disconnectDuringStopKeepsItsOutcomeUnknown() = scenario { controller, transport ->
        val operation = GCodeOperation(listOf("G4 P0"), CommandSource.MDI)
        controller.run(operation)
        assertEquals("N1 G4 P0\n", transport.nextNonStatusWrite())
        transport.onWrite = { if (it == "\u0019") transport.disconnect() }
        assertIs<RealtimeOutcome.Unconfirmed>(controller.stop(operation))
        assertEquals("\u0019", transport.nextNonStatusWrite())
        assertFailsWith<IllegalStateException> { controller.executeLine("G4 P0") }
    }
}
