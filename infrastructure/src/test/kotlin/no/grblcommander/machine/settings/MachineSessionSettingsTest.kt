package no.grblcommander.machine.settings

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import no.grblcommander.machine.session.GrblMachineSession
import no.grblcommander.machine.session.InMemoryTransport
import no.grblcommander.machine.session.RealtimeOutcome
import no.grblcommander.machine.session.SESSION_TEST_TIMEOUT
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class MachineSessionSettingsTest {
    @Test fun reportsUpdateDuringAQueryWithoutConsumingItsReply() = scenario { session, transport ->
        val query = async { session.executeLine("$$") }
        assertEquals("$$\n", transport.writes.receive())
        transport.emit("$110=5000.000\r\n<Idle|MPos:1,2,3>\n$120=100\n")
        session.state.first { it.lastMessage == "$120=100" }
        val before = session.machineSettings
        assertEquals("5000.000", before[110]?.value)
        assertFalse(query.isCompleted)
        transport.emit("ok\n")
        val reply = query.await()
        assertTrue(reply.accepted)
        assertEquals(listOf("$110=5000.000", "$120=100"), reply.responseLines)

        val refresh = async { session.executeLine("$+") }
        assertEquals("$+\n", transport.writes.receive())
        transport.emit("$110=5500\n$110=6000\n$120\nerror:3\n")
        assertEquals(3, refresh.await().errorCode)
        assertEquals("6000", session.machineSettings[110]?.value)
        assertEquals("100", session.machineSettings[120]?.value)
        assertEquals("5000.000", before[110]?.value)
    }

    @Test fun anAcknowledgedWriteNeedsAReportedValueToRefreshTheSnapshot() = scenario { session, transport ->
        transport.emit("$110=5000\n")
        session.state.first { it.lastMessage == "$110=5000" }
        assertEquals("5000", session.machineSettings[110]?.value)
        val write = async { session.executeLine("$110=6000") }
        assertEquals("$110=6000\n", transport.writes.receive())
        transport.emit("ok\n")
        assertTrue(write.await().accepted)
        assertEquals("5000", session.machineSettings[110]?.value)
        val read = async { session.executeLine("$110") }
        assertEquals("$110\n", transport.writes.receive())
        transport.emit("$110=6000.000\nok\n")
        assertTrue(read.await().accepted)
        assertEquals("6000.000", session.machineSettings[110]?.value)
        assertTrue(transport.writes.tryReceive().isFailure)
    }

    @Test fun observationsSurviveResetButStayWithTheirConnection() = scenario { session, transport ->
        transport.emit("$300= My CNC=a \r\n")
        session.state.first { it.lastMessage == "$300= My CNC=a " }
        assertIs<RealtimeOutcome.Success>(session.reset())
        val saved = session.machineSettings
        assertEquals(" My CNC=a ", saved[300]?.value)
        session.close()
        session.awaitClosed()
        assertEquals(0, session.machineSettings.size)
        assertEquals(" My CNC=a ", saved[300]?.value)

        val replacement = GrblMachineSession(InMemoryTransport(), this)
        try {
            replacement.connect()
            assertEquals(0, replacement.machineSettings.size)
        } finally {
            replacement.close()
            replacement.awaitClosed()
        }
    }

    private fun scenario(test: suspend CoroutineScope.(GrblMachineSession, InMemoryTransport) -> Unit) = runBlocking {
        withTimeout(SESSION_TEST_TIMEOUT) {
            val transport = InMemoryTransport()
            val session = GrblMachineSession(transport, this)
            try {
                session.connect()
                assertEquals("?", transport.writes.receive())
                assertEquals(0, session.machineSettings.size)
                test(session, transport)
            } finally {
                session.close()
                session.awaitClosed()
            }
        }
    }
}
