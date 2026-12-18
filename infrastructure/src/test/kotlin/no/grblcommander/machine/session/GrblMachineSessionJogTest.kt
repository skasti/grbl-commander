package no.grblcommander.machine.session

import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class GrblMachineSessionJogTest {
    @Test fun `jog uses ordinary epoch admission and correlates its line response`() = runBlocking<Unit> {
        withTimeout(SESSION_TEST_TIMEOUT) {
            val transport = InMemoryTransport()
            val session = GrblMachineSession(transport, this)
            try {
                session.connect()
                assertEquals("?", transport.writes.receive())
                val request = JogRequest(JogRequest.Axis.X, -0.25, 100.0)
                assertFailsWith<CommandCorrelationException> { session.jog(request, session.normalCommandEpoch - 1) }
                assertTrue(transport.writes.tryReceive().isFailure)
                val jog = async { session.jog(request) }
                assertEquals("\$J=G91 G21 X-0.25 F100\n", transport.writes.receive())
                transport.emit("error:20\n")
                assertEquals(20, jog.await().errorCode)
            } finally {
                session.close()
                session.awaitClosed()
            }
        }
    }

    @Test fun `cancel writes one realtime byte without waiting for the jog reply`() = runBlocking<Unit> {
        withTimeout(SESSION_TEST_TIMEOUT) {
            val transport = InMemoryTransport()
            val session = GrblMachineSession(transport, this)
            try {
                session.connect()
                assertEquals("?", transport.writes.receive())
                val jog = async { session.jog(JogRequest(JogRequest.Axis.Y, 1.0, 20.0)) }
                assertEquals("\$J=G91 G21 Y1 F20\n", transport.writes.receive())
                assertIs<RealtimeOutcome.Success>(session.jogCancel())
                assertEquals(byteArrayOf(0x85.toByte()).decodeToString(), transport.writes.receive())
                assertTrue(transport.writes.tryReceive().isFailure)
                assertFalse(jog.isCompleted)
                transport.emit("ok\n")
                assertTrue(jog.await().accepted)
            } finally {
                session.close()
                session.awaitClosed()
            }
        }
    }
}
