package no.grblcommander.core.controller

import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import no.grblcommander.core.CORE_TEST_TIMEOUT
import no.grblcommander.core.commands.CommandSource
import no.grblcommander.core.connection.ConnectionTestTransport
import no.grblcommander.machine.session.GrblMachineSession
import no.grblcommander.machine.session.StopOutcome
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class StopTest {
    private fun scenario(
        status: String = "<Idle|FW:grblHAL>",
        block: suspend CoroutineScope.(Controller, ConnectionTestTransport) -> Unit,
    ) = runBlocking {
        withTimeout(CORE_TEST_TIMEOUT) {
            val transport = ConnectionTestTransport().apply { statusReport = status }
            val session = GrblMachineSession(transport, this, handshakeTimeout = 1.seconds)
            val controller = Controller(this)
            try {
                controller.connect(session)
                block(controller, transport)
            } finally {
                controller.close()
            }
        }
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
        val outcome = assertIs<StopOutcome.FirmwareReported>(stop.await())
        assertEquals("Door:0", outcome.status?.executionState)
        operation.awaitFinished()
        assertNull(controller.activeOperation.value)
        assertEquals(GCodeOperation.Phase.INTERRUPTED, operation.progress.value.phase)
        assertTrue(transport.drainWrites().all { it == "?" })
        controller.state.first { it.normalCommandsSynchronized }
        val next = GCodeOperation(listOf("G4 P0"), CommandSource.MDI)
        assertFailsWith<IllegalStateException> { controller.run(next) }

        transport.statusReport = "<Idle|FW:grblHAL>"
        transport.emit("<Idle|FW:grblHAL>\n")
        controller.state.first { it.status?.executionState == "Idle" }
        controller.run(next)
        assertEquals("G4 P0\n", transport.nextNonStatusWrite())
        assertFailsWith<IllegalStateException> { controller.stop(operation) }
        assertTrue(transport.drainWrites().all { it == "?" })
    }

    @Test fun messageOutsideAStopAttemptDoesNotInterruptTheCommand() = scenario { controller, transport ->
        val operation = GCodeOperation(listOf("(MSG,Stop)", "G4 P0"), CommandSource.MDI)
        controller.run(operation)
        assertEquals("(MSG,Stop)\n", transport.nextNonStatusWrite())
        transport.emit("[MSG:Stop]\nok\n")
        assertEquals("G4 P0\n", transport.nextNonStatusWrite())
        assertSame(operation, controller.activeOperation.value)
        assertFalse(controller.state.value.resetRequired)
    }

    @Test fun confirmedStopWithNoNewStatusDoesNotRequireReset() = scenario { controller, transport ->
        val operation = GCodeOperation(listOf("G4 P0"), CommandSource.MDI)
        controller.run(operation)
        assertEquals("G4 P0\n", transport.nextNonStatusWrite())
        transport.autoStatus = false
        transport.onWrite = { if (it == "\u0019") transport.emit("[MSG:Stop]\n") }
        val outcome = assertIs<StopOutcome.FirmwareReported>(controller.stop(operation))
        assertNull(outcome.status)
        assertEquals("\u0019", transport.nextNonStatusWrite())
        operation.awaitFinished()
        controller.state.first { it.status == null && it.normalCommandsSynchronized }
        val next = GCodeOperation(listOf("G4 P0"), CommandSource.MDI)
        assertFailsWith<IllegalStateException> { controller.run(next) }
        transport.emit("<Idle|FW:grblHAL>\n")
        controller.state.first { it.status?.executionState == "Idle" }
        controller.run(next)
        assertEquals("G4 P0\n", transport.nextNonStatusWrite())
    }

    @Test fun idleWithoutStopFeedbackCannotReopenAdmission() = scenario { controller, transport ->
        val operation = GCodeOperation(listOf("G4 P0"), CommandSource.MDI)
        controller.run(operation)
        assertEquals("G4 P0\n", transport.nextNonStatusWrite())
        assertIs<StopOutcome.Unconfirmed>(controller.stop(operation))
        assertEquals("\u0019", transport.nextNonStatusWrite())
        assertFailsWith<IllegalStateException> { controller.executeLine("G4 P0") }
    }

    @Test fun unconfirmedStopRestrictionBelongsToTheRetiredSession() = scenario { controller, transport ->
        val operation = GCodeOperation(listOf("G4 P0"), CommandSource.MDI)
        controller.run(operation)
        assertEquals("G4 P0\n", transport.nextNonStatusWrite())
        assertIs<StopOutcome.Unconfirmed>(controller.stop(operation))
        assertEquals("\u0019", transport.nextNonStatusWrite())
        controller.state.first { it.resetRequired }

        val replacement = ConnectionTestTransport()
        controller.connect(GrblMachineSession(replacement, this))
        controller.run(GCodeOperation(listOf("G4 P0"), CommandSource.MDI))
        assertEquals("G4 P0\n", replacement.nextNonStatusWrite())
    }

    @Test fun unidentifiedFirmwareReceivesNoStopByte() = scenario("<Idle>") { controller, transport ->
        val operation = GCodeOperation(listOf("G4 P0"), CommandSource.MDI)
        controller.run(operation)
        assertEquals("G4 P0\n", transport.nextNonStatusWrite())
        assertIs<StopOutcome.Unavailable>(controller.stop(operation))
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
        assertIs<StopOutcome.Unavailable>(controller.stop(operation))
        assertTrue(transport.drainWrites().all { it == "?" })
    }

    @Test fun uncertainStopWriteIsNeverRetried() = scenario { controller, transport ->
        val operation = GCodeOperation(listOf("G4 P0"), CommandSource.MDI)
        controller.run(operation)
        assertEquals("G4 P0\n", transport.nextNonStatusWrite())
        transport.onWrite = { if (it == "\u0019") throw IOException("transport write outcome unknown") }
        assertIs<StopOutcome.Unconfirmed>(controller.stop(operation))
        assertEquals("\u0019", transport.nextNonStatusWrite())
        assertTrue(transport.drainWrites().all { it == "?" })
        assertFailsWith<IllegalStateException> { controller.executeLine("G4 P0") }
    }

    @Test fun disconnectDuringStopKeepsItsOutcomeUnknown() = scenario { controller, transport ->
        val operation = GCodeOperation(listOf("G4 P0"), CommandSource.MDI)
        controller.run(operation)
        assertEquals("G4 P0\n", transport.nextNonStatusWrite())
        transport.onWrite = { if (it == "\u0019") transport.disconnect() }
        assertIs<StopOutcome.Unconfirmed>(controller.stop(operation))
        assertEquals("\u0019", transport.nextNonStatusWrite())
        assertFailsWith<IllegalStateException> { controller.executeLine("G4 P0") }
    }
}
