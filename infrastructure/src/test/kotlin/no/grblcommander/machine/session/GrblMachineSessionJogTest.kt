package no.grblcommander.machine.session

import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class GrblMachineSessionJogTest {
    @Test fun `writes one signed move and owns its ordinary acknowledgment`() = runBlocking<Unit> {
        withTimeout(SESSION_TEST_TIMEOUT) {
            val transport = InMemoryTransport()
            val session = GrblMachineSession(transport, this)
            try {
                session.connect()
                assertEquals("?", transport.writes.receive())
                transport.emit("[FIRMWARE:grblHAL]\n[AXS:3:XYZ]\n<Idle|MPos:0,0,0>\n")
                session.state.first { it.reportSequence > 1 }
                val move = async { session.jog(JogRequest(JogRequest.Axis.X, -0.25, 100.0)) }
                assertEquals("\$J=G91 G21 X-0.25 F100\n", transport.writes.receive())
                transport.emit("ok\n")
                assertTrue(move.await().accepted)
            } finally {
                session.close()
                session.awaitClosed()
            }
        }
    }

    @Test fun `invalid or unconfirmed motion does not reach the writer`() = runBlocking<Unit> {
        withTimeout(SESSION_TEST_TIMEOUT) {
            val transport = InMemoryTransport()
            val session = GrblMachineSession(transport, this)
            try {
                session.connect()
                assertEquals("?", transport.writes.receive())
                assertFailsWith<IllegalArgumentException> { JogRequest(JogRequest.Axis.X, 0.0, 10.0) }
                assertFailsWith<IllegalStateException> {
                    session.jog(JogRequest(JogRequest.Axis.X, 1.0, 10.0))
                }
                assertTrue(transport.writes.tryReceive().isFailure)
            } finally {
                session.close()
                session.awaitClosed()
            }
        }
    }
}
