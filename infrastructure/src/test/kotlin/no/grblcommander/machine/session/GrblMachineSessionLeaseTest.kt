package no.grblcommander.machine.session

import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class GrblMachineSessionLeaseTest {
    @Test fun `exclusive byte access retires queued lines and allows clean return`() = withSession { session, transport ->
        val active = async(start = CoroutineStart.UNDISPATCHED) { session.executeLine("G4 P0") }
        assertEquals("G4 P0\n", transport.writes.receive())
        val queued = async(start = CoroutineStart.UNDISPATCHED) {
            assertFailsWith<IOException> { session.executeLine("\$G") }
        }
        val acquisition = async(start = CoroutineStart.UNDISPATCHED) { session.lease() }
        assertNull(transport.writes.tryReceive().getOrNull())
        assertIs<RealtimeOutcome.Success>(session.feedHold())
        assertEquals("!", transport.writes.receive())
        transport.emit("ok\r\n")
        assertTrue(active.await().accepted)
        assertEquals("?", transport.writes.receive())
        val lease = acquisition.await()
        queued.await()
        assertFailsWith<IOException> { session.lease() }
        assertFailsWith<IOException> { session.executeLine("\$I") }
        assertFailsWith<IOException> { session.queryStatus() }
        for (command in RealtimeCommand.entries) assertIs<RealtimeOutcome.Unavailable>(session.sendRealtime(command))
        assertIs<RealtimeOutcome.Unavailable>(session.stop())
        assertNull(transport.writes.tryReceive().getOrNull())

        transport.emit(byteArrayOf(0, 1, 2, 3))
        val buffer = ByteArray(4)
        assertEquals(4, lease.read(buffer))
        assertContentEquals(byteArrayOf(0, 1, 2, 3), buffer)
        lease.write(byteArrayOf(6))
        assertEquals("\u0006", transport.writes.receive())
        lease.releaseCleanly()

        assertFailsWith<IOException> { lease.read(buffer) }
        assertFailsWith<IOException> { lease.write(byteArrayOf(6)) }
        assertFailsWith<IOException> { lease.renew(1.seconds) }
        assertEquals("Idle", session.queryStatus().executionState)
        assertEquals("?", transport.writes.receive())
        assertEquals(1, transport.connectCount)
    }

    @Test fun `no report and a non Idle report both prevent admission`() = withSession { session, transport ->
        transport.autoStatus = false
        assertFailsWith<IOException> { session.lease(acquisitionTimeout = 100.milliseconds) }
        assertEquals("?", transport.writes.receive())
        transport.autoStatus = true
        transport.statusReport = "<Run>"
        assertFailsWith<IOException> { session.lease() }
        assertEquals("?", transport.writes.receive())
        assertTrue(session.state.value.normalCommandsSynchronized)
    }

    @Test fun `acquisition waits for the whole read and preserves bytes on both sides`() = withSession { session, transport ->
        val writerEntered = CompletableDeferred<Unit>()
        val finishWrite = CompletableDeferred<Unit>()
        transport.onWrite = {
            if (it == "!") {
                writerEntered.complete(Unit)
                finishWrite.await()
            }
        }
        val realtime = async { session.feedHold() }
        writerEntered.await()
        assertEquals("!", transport.writes.receive())
        transport.autoStatus = false
        val acquisition = async(start = CoroutineStart.UNDISPATCHED) { session.lease() }
        assertNull(transport.writes.tryReceive().getOrNull())
        finishWrite.complete(Unit)
        assertIs<RealtimeOutcome.Success>(realtime.await())
        assertEquals("?", transport.writes.receive())
        transport.emit("<Idle>\r\n[ordinary]\r\n")
        val lease = acquisition.await()
        assertEquals("[ordinary]", session.state.value.lastMessage)
        transport.emit(byteArrayOf(0x15))
        val buffer = ByteArray(1)
        assertEquals(1, lease.read(buffer))
        assertContentEquals(byteArrayOf(0x15), buffer)
        lease.releaseCleanly()
    }

    @Test fun `cancelling acquisition leaves the old response owned by its command`() = withSession { session, transport ->
        val active = async(start = CoroutineStart.UNDISPATCHED) { session.executeLine("\$G") }
        assertEquals("\$G\n", transport.writes.receive())
        val acquisition = async(start = CoroutineStart.UNDISPATCHED) { session.lease() }
        acquisition.cancelAndJoin()
        transport.emit("ok\r\n")
        assertTrue(active.await().accepted)
        assertEquals("Idle", session.queryStatus().executionState)
        assertEquals("?", transport.writes.receive())
    }

    @Test fun `renewal prevents expiry and an abandoned read only lease eventually restores service`() =
        withSession { session, transport ->
            val lease = session.lease(duration = 250.milliseconds)
            assertEquals("?", transport.writes.receive())
            lease.renew(1.seconds)
            assertNull(withTimeoutOrNull(400.milliseconds) { transport.writes.receive() })
            assertIs<RealtimeOutcome.Unavailable>(session.feedHold())
            assertEquals("?", transport.writes.receive())
            session.state.first { it.normalCommandsSynchronized }
            assertFailsWith<IOException> { lease.renew(1.seconds) }
            assertIs<RealtimeOutcome.Success>(session.feedHold())
            assertEquals("!", transport.writes.receive())
        }

    @Test fun `expiry waits for outgoing I O and status cannot clear uncertain command correlation`() =
        withSession { session, transport ->
            val lease = session.lease(duration = 200.milliseconds, recoveryDelay = 150.milliseconds)
            assertEquals("?", transport.writes.receive())
            val finishWrite = CompletableDeferred<Unit>()
            transport.onWrite = { if (it == "\u0001") finishWrite.await() }
            val rawWrite = async(start = CoroutineStart.UNDISPATCHED) {
                assertFailsWith<IOException> { lease.write(byteArrayOf(1)) }
            }
            assertEquals("\u0001", transport.writes.receive())
            assertNull(withTimeoutOrNull(300.milliseconds) { transport.writes.receive() })
            assertFailsWith<IOException> { lease.write(byteArrayOf(2)) }
            finishWrite.complete(Unit)
            rawWrite.await()
            assertNull(withTimeoutOrNull(75.milliseconds) { transport.writes.receive() })
            assertEquals("?", transport.writes.receive())
            session.state.first { it.status != null }
            assertTrue(session.state.value.resetRequired)
            assertFailsWith<IOException> { session.executeLine("\$G") }
            var reset = session.reset()
            while (reset is RealtimeOutcome.Unavailable) {
                yield()
                reset = session.reset()
            }
            assertIs<RealtimeOutcome.Success>(reset)
            assertFalse(session.state.value.resetRequired)
        }

    @Test fun `a missing recovery report requires explicit recovery and disposal revokes access`() =
        withSession { session, transport ->
            val lease = session.lease()
            assertEquals("?", transport.writes.receive())
            transport.autoStatus = false
            lease.close()
            assertEquals("?", transport.writes.receive())
            session.state.first { it.resetRequired }
            assertFalse(session.state.value.normalCommandsSynchronized)
            assertTrue(transport.isConnected)
            session.close()
            session.awaitClosed()
            assertTrue(transport.closed)
            assertFailsWith<IOException> { lease.renew(1.seconds) }
        }

    @Test fun `disposing a live lease revokes its view`() = withSession { session, transport ->
        val lease = session.lease()
        session.close()
        session.awaitClosed()
        assertTrue(transport.closed)
        assertFailsWith<IOException> { lease.read(ByteArray(1)) }
        assertFailsWith<IOException> { lease.write(byteArrayOf(0)) }
    }

    private fun withSession(
        test: suspend CoroutineScope.(GrblMachineSession, InMemoryTransport) -> Unit,
    ) = runBlocking {
        withTimeout(5.seconds) {
            val transport = InMemoryTransport(readPollTimeout = 10.milliseconds)
            val session = GrblMachineSession(transport, this, commandTimeout = 500.milliseconds)
            try {
                session.connect()
                assertEquals("?", transport.writes.receive())
                test(session, transport)
            } finally {
                session.close()
                session.awaitClosed()
            }
        }
    }

    private suspend fun GrblMachineSession.lease(
        acquisitionTimeout: Duration = 1.seconds,
        duration: Duration = 2.seconds,
        recoveryDelay: Duration = 50.milliseconds,
    ) = acquireTransportLease(acquisitionTimeout, duration, recoveryDelay)
}
