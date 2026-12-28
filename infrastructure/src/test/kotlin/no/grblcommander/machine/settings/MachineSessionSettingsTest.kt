package no.grblcommander.machine.settings

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import no.grblcommander.machine.session.GrblMachineSession
import no.grblcommander.machine.session.InMemoryTransport
import no.grblcommander.machine.session.RealtimeOutcome
import no.grblcommander.machine.session.SESSION_TEST_TIMEOUT

class MachineSessionSettingsTest {
    @Test fun reportsUpdateDuringAQueryWithoutConsumingItsReply() = scenario { session, transport ->
        val query = async { session.executeLine("$$") }
        assertEquals("$$\n", transport.writes.receive())
        transport.emit("$110=5000.000\r\n<Idle|MPos:1,2,3>\n$120=100\n")
        session.state.first { it.lastMessage == "$120=100" }
        val before = session.machineSettings.snapshot()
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
        assertEquals("6000", session.machineSettings[110].value.value)
        assertEquals("100", session.machineSettings[120].value.value)
        assertEquals("5000.000", before[110]?.value)
    }

    @Test fun anAcknowledgedWriteNeedsAReportedValueToRefreshTheFlow() = scenario { session, transport ->
        val rate = session.machineSettings[110]
        assertEquals(MachineSetting(110), rate.value)
        transport.emit("$110=5000\n")
        assertEquals("5000", rate.first { it.value != null }.value)
        val write = async { session.executeLine("$110=6000") }
        assertEquals("$110=6000\n", transport.writes.receive())
        transport.emit("ok\n")
        assertTrue(write.await().accepted)
        assertEquals("5000", rate.value.value)
        val read = async { session.executeLine("$110") }
        assertEquals("$110\n", transport.writes.receive())
        transport.emit("$110=6000.000\nok\n")
        assertTrue(read.await().accepted)
        assertEquals("6000.000", rate.value.value)
        assertTrue(transport.writes.tryReceive().isFailure)
    }

    @Test fun observationsSurviveResetButStayWithTheirConnection() = scenario { session, transport ->
        transport.emit("$300= My CNC=a \r\n")
        session.state.first { it.lastMessage == "$300= My CNC=a " }
        assertIs<RealtimeOutcome.Success>(session.reset())
        val name = session.machineSettings[300]
        val saved = session.machineSettings.snapshot()
        assertEquals(" My CNC=a ", saved[300]?.value)
        session.close()
        session.awaitClosed()
        assertEquals(MachineSetting(300), name.value)
        assertTrue(session.machineSettings.snapshot().isEmpty())
        assertEquals(" My CNC=a ", saved[300]?.value)

        val nextTransport = InMemoryTransport()
        val replacement = GrblMachineSession(nextTransport, this)
        try {
            replacement.connect()
            val nextName = replacement.machineSettings[300]
            assertEquals(MachineSetting(300), nextName.value)
            nextTransport.emit("$300=Other CNC\n")
            nextName.first { it.value == "Other CNC" }
            assertEquals(MachineSetting(300), name.value)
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
                assertTrue(session.machineSettings.snapshot().isEmpty())
                test(session, transport)
            } finally {
                session.close()
                session.awaitClosed()
            }
        }
    }
}
