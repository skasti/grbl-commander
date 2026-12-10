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
    @Test fun `exclusive byte access retires queued lines and returns the stream on close`() = withSession { session, transport ->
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
        lease.close()
        released.await()

        assertFailsWith<IOException> { lease.read(buffer) }
        assertFailsWith<IOException> { lease.write(byteArrayOf(6)) }
        assertNull(session.state.value.status)
        assertNull(transport.writes.tryReceive().getOrNull())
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
        acquisition.await().close()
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
        lease.close()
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

    @Test fun `close waits for an in flight write before ordinary commands resume`() =
        withSession { session, transport ->
            val lease = session.leaseAfterStatusPoll(recoveryDelay = 100.milliseconds)
            assertEquals("?", transport.writes.receive())
            val finishWrite = CompletableDeferred<Unit>()
            transport.onWrite = { if (it == "\u0001") finishWrite.await() }
            val rawWrite = async(start = CoroutineStart.UNDISPATCHED) {
                assertFailsWith<IOException> { lease.write(byteArrayOf(1)) }
            }
            assertEquals("\u0001", transport.writes.receive())
            val released = async(start = CoroutineStart.UNDISPATCHED) { lease.awaitReleased() }
            lease.close()
            try {
                assertFailsWith<IOException> { lease.write(byteArrayOf(2)) }
                assertFailsWith<IOException> { session.executeLine("\$G") }
                assertNull(withTimeoutOrNull(200.milliseconds) { transport.writes.receive() })
                assertFalse(released.isCompleted)
            } finally {
                finishWrite.complete(Unit)
            }
            rawWrite.await()
            released.await()
            val ordinary = async(start = CoroutineStart.UNDISPATCHED) {
                session.executeLine("\$G")
            }
            assertEquals("\$G\n", transport.writes.receive())
            transport.emit("ok\r\n")
            assertTrue(ordinary.await().accepted)
        }

    @Test fun `closing a read only lease drains trailing bytes and restores service`() = withSession { session, transport ->
        val lease = session.leaseAfterStatusPoll(recoveryDelay = 400.milliseconds)
        assertEquals("?", transport.writes.receive())
        val released = async(start = CoroutineStart.UNDISPATCHED) { lease.awaitReleased() }

        assertIs<RealtimeOutcome.Unavailable>(session.feedHold())
        assertFalse(released.isCompleted)
        lease.close()
        transport.emit(ByteArray(4_097) { 0x15 })
        delay(260.milliseconds)
        transport.emit("ok\r\n")
        delay(230.milliseconds)
        assertFalse(released.isCompleted)
        assertIs<RealtimeOutcome.Unavailable>(session.feedHold())

        released.await()
        assertTrue(session.state.value.normalCommandsSynchronized)
        assertIs<RealtimeOutcome.Success>(session.feedHold())
        assertEquals("!", transport.writes.receive())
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
        recoveryDelay: Duration = 50.milliseconds,
    ) = acquireTransportLease(acquisitionTimeout, recoveryDelay)

    private suspend fun GrblMachineSession.leaseAfterStatusPoll(
        recoveryDelay: Duration = 50.milliseconds,
    ) = coroutineScope {
        val acquisition = async(start = CoroutineStart.UNDISPATCHED) { lease(recoveryDelay = recoveryDelay) }
        assertIs<RealtimeOutcome.Success>(sendRealtime(RealtimeCommand.STATUS_QUERY))
        acquisition.await()
    }
}
