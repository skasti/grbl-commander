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
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

class StopTest {
    private fun scenario(
        status: String = "<Idle|FW:grblHAL>",
        block: suspend CoroutineScope.(Controller, ConnectionTestTransport) -> Unit,
    ) = runBlocking {
        withTimeout(CORE_TEST_TIMEOUT) {
            val transport = ConnectionTestTransport().apply { statusReport = status }
            val session = GrblMachineSession(transport, this, handshakeTimeout = 1000.milliseconds)
            val controller = Controller(this)
            try {
                controller.connect(session)
                block(controller, transport)
            } finally {
                controller.close()
            }
        }
    }

    @Test fun abortsWithoutWaitingForTheAckAndRequiresResetEvenWhenFirmwareReportsStop() = scenario { controller, transport ->
        val operation = Operation(listOf("G1 X1", "G1 X2", "G1 X3"), CommandSource.MDI, bufferCapacity = 1)
        controller.run(operation)
        assertEquals("N1 G1 X1\n", transport.nextNonStatusWrite())

        transport.onWrite = { command ->
            if (command == "\u0019") {
                transport.statusReport = "<Door:0|FW:grblHAL>"
                transport.emit("[MSG:Stop]\nok\n")
            }
        }
        val stop = async { controller.stop(operation) }
        assertEquals("\u0019", transport.nextNonStatusWrite())
        val outcome = assertIs<StopOutcome.FirmwareReported>(stop.await())
        assertEquals("Door:0", outcome.status.executionState)
        assertNull(controller.activeOperation.value)
        assertEquals(Operation.Phase.INTERRUPTED, operation.progress.value.phase)
        assertTrue(transport.drainWrites().all { it == "?" })
        controller.state.first { it.resetRequired }
        val next = Operation(listOf("G4 P0"), CommandSource.MDI)
        assertFailsWith<IllegalStateException> { controller.run(next) }

        transport.statusReport = "<Idle|FW:grblHAL>"
        controller.reset()
        assertEquals("\u0018", transport.nextNonStatusWrite())
        controller.run(next)
        assertEquals("G4 P0\n", transport.nextNonStatusWrite())
        assertFailsWith<IllegalStateException> { controller.stop(operation) }
        assertTrue(transport.drainWrites().all { it == "?" })
    }

    @Test fun idleWithoutStopFeedbackCannotReopenAdmission() = scenario { controller, transport ->
        val operation = Operation(listOf("G4 P0"), CommandSource.MDI)
        controller.run(operation)
        assertEquals("G4 P0\n", transport.nextNonStatusWrite())
        assertIs<StopOutcome.Unconfirmed>(controller.stop(operation))
        assertEquals("\u0019", transport.nextNonStatusWrite())
        assertFailsWith<IllegalStateException> { controller.executeLine("G4 P0") }
    }

    @Test fun unidentifiedFirmwareReceivesNoStopByte() = scenario("<Idle>") { controller, transport ->
        val operation = Operation(listOf("G4 P0"), CommandSource.MDI)
        controller.run(operation)
        assertEquals("G4 P0\n", transport.nextNonStatusWrite())
        assertIs<StopOutcome.Unavailable>(controller.stop(operation))
        assertTrue(transport.drainWrites().all { it == "?" })
        assertFailsWith<IllegalStateException> { controller.executeLine("G4 P0") }
    }

    @Test fun homingDoesNotReceiveFirmwareStop() = scenario { controller, transport ->
        val operation = Operation(listOf("\$H"), CommandSource.MDI)
        controller.run(operation)
        assertEquals("\$H\n", transport.nextNonStatusWrite())
        transport.autoStatus = false
        transport.emit("<Home|FW:grblHAL>\n")
        controller.state.first { it.status?.executionState == "Home" }
        assertIs<StopOutcome.Unavailable>(controller.stop(operation))
        assertTrue(transport.drainWrites().all { it == "?" })
    }

    @Test fun uncertainStopWriteIsNeverRetried() = scenario { controller, transport ->
        val operation = Operation(listOf("G4 P0"), CommandSource.MDI)
        controller.run(operation)
        assertEquals("G4 P0\n", transport.nextNonStatusWrite())
        transport.onWrite = { if (it == "\u0019") throw IOException("transport write outcome unknown") }
        assertIs<StopOutcome.Unconfirmed>(controller.stop(operation))
        assertEquals("\u0019", transport.nextNonStatusWrite())
        assertTrue(transport.drainWrites().all { it == "?" })
        assertFailsWith<IllegalStateException> { controller.executeLine("G4 P0") }
    }

    @Test fun disconnectDuringStopKeepsItsOutcomeUnknown() = scenario { controller, transport ->
        val operation = Operation(listOf("G4 P0"), CommandSource.MDI)
        controller.run(operation)
        assertEquals("G4 P0\n", transport.nextNonStatusWrite())
        transport.onWrite = { if (it == "\u0019") transport.disconnect() }
        assertIs<StopOutcome.Unconfirmed>(controller.stop(operation))
        assertEquals("\u0019", transport.nextNonStatusWrite())
        assertFailsWith<IllegalStateException> { controller.executeLine("G4 P0") }
    }
}
