package no.grblcommander.machine.session

import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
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
        val poller = launch {
            while (!acquisition.isCompleted) {
                if (session.sendRealtime(RealtimeCommand.STATUS_QUERY) is RealtimeOutcome.Success) {
                    assertEquals("?", transport.writes.receive())
                }
                delay(20.milliseconds)
            }
        }
        val lease = acquisition.await()
        poller.join()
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
        val released = async(start = CoroutineStart.UNDISPATCHED) { lease.awaitReleased() }
        assertFalse(released.isCompleted)
        lease.releaseCleanly()
        released.await()

        assertFailsWith<IOException> { lease.read(buffer) }
        assertFailsWith<IOException> { lease.write(byteArrayOf(6)) }
        assertFailsWith<IOException> { lease.renew(1.seconds) }
        assertEquals("Idle", session.queryStatus().executionState)
        assertEquals("?", transport.writes.receive())
        assertEquals(1, transport.connectCount)
    }

    @Test fun `acquisition without a later report times out without sending a status request`() = withSession { session, transport ->
        assertFailsWith<IOException> { session.lease(acquisitionTimeout = 100.milliseconds) }
        assertNull(transport.writes.tryReceive().getOrNull())
        assertTrue(session.state.value.normalCommandsSynchronized)
    }

    @Test fun `acquisition waits through non Idle reports until ordinary polling observes Idle`() = withSession { session, transport ->
        transport.autoStatus = false
        val acquisition = async(start = CoroutineStart.UNDISPATCHED) { session.lease() }
        assertNull(transport.writes.tryReceive().getOrNull())
        assertFalse(acquisition.isCompleted)

        assertIs<RealtimeOutcome.Success>(session.sendRealtime(RealtimeCommand.STATUS_QUERY))
        assertEquals("?", transport.writes.receive())
        transport.emit("<Run>\r\n")
        session.state.first { it.status?.executionState == "Run" }
        assertFalse(acquisition.isCompleted)
        assertNull(transport.writes.tryReceive().getOrNull())

        assertIs<RealtimeOutcome.Success>(session.sendRealtime(RealtimeCommand.STATUS_QUERY))
        assertEquals("?", transport.writes.receive())
        transport.emit("<Idle>\r\n")
        acquisition.await().releaseCleanly()
        assertNull(transport.writes.tryReceive().getOrNull())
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
        transport.emit("<Idle>\r\n[ordinary]\r\n")
        session.state.first { it.lastMessage == "[ordinary]" }
        assertFalse(acquisition.isCompleted)
        finishWrite.complete(Unit)
        assertIs<RealtimeOutcome.Success>(realtime.await())
        val lease = acquisition.await()
        assertEquals("[ordinary]", session.state.value.lastMessage)
        assertNull(transport.writes.tryReceive().getOrNull())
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
            val lease = session.leaseAfterStatusPoll(duration = 250.milliseconds)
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
            val lease = session.leaseAfterStatusPoll(duration = 200.milliseconds, recoveryDelay = 150.milliseconds)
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
            val lease = session.leaseAfterStatusPoll()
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

    @Test fun `unclean release drains trailing bytes and restarts the quiet period`() = withSession { session, transport ->
        val lease = session.leaseAfterStatusPoll(recoveryDelay = 400.milliseconds)
        assertEquals("?", transport.writes.receive())
        val released = async(start = CoroutineStart.UNDISPATCHED) { lease.awaitReleased() }

        lease.close()
        transport.emit(ByteArray(4_097) { 0x15 })
        assertNull(withTimeoutOrNull(260.milliseconds) { transport.writes.receive() })
        transport.emit("ok\r\n")
        assertNull(withTimeoutOrNull(230.milliseconds) { transport.writes.receive() })
        assertFalse(released.isCompleted)

        released.await()
        assertEquals("?", transport.writes.receive())
        val recovered = session.state.first { it.normalCommandsSynchronized }
        assertEquals("Idle", recovered.status?.executionState)
        assertFalse(recovered.resetRequired)
    }

    @Test fun `disposing a live lease revokes its view`() = withSession { session, transport ->
        val lease = session.leaseAfterStatusPoll()
        val released = async(start = CoroutineStart.UNDISPATCHED) { lease.awaitReleased() }
        session.close()
        released.await()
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

    private suspend fun GrblMachineSession.leaseAfterStatusPoll(
        duration: Duration = 2.seconds,
        recoveryDelay: Duration = 50.milliseconds,
    ) = coroutineScope {
        val acquisition = async(start = CoroutineStart.UNDISPATCHED) { lease(duration = duration, recoveryDelay = recoveryDelay) }
        assertIs<RealtimeOutcome.Success>(sendRealtime(RealtimeCommand.STATUS_QUERY))
        acquisition.await()
    }
}
