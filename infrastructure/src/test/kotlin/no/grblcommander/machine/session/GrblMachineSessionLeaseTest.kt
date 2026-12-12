package no.grblcommander.machine.session

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import no.grblcommander.machine.transport.TransportLease
import org.junit.jupiter.api.RepeatedTest
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class GrblMachineSessionLeaseTest {
    @Test fun `exclusive byte access retires queued lines and returns the stream on close`() = withSession { session, transport ->
        val active = async(start = CoroutineStart.UNDISPATCHED) { session.executeLine("G4 P0") }
        assertEquals("G4 P0\n", transport.writes.receive())
        val acquisition = async(start = CoroutineStart.UNDISPATCHED) { session.lease() }
        val queued = async(start = CoroutineStart.UNDISPATCHED) {
            assertFailsWith<IOException> { session.executeLine("\$G") }
        }
        assertNull(transport.writes.tryReceive().getOrNull())
        assertIs<RealtimeOutcome.Success>(session.feedHold())
        assertEquals("!", transport.writes.receive())
        transport.emit("ok\r\n")
        assertTrue(active.await().accepted)
        val lease = acquisition.await()
        queued.await()
        val leasedSnapshot = session.state.value
        val reason = "Transport is reserved for a lease"
        assertEquals(reason, assertFailsWith<IOException> { session.lease() }.message)
        assertEquals(reason, assertFailsWith<IOException> { session.executeLine("\$I") }.message)
        assertEquals(reason, assertFailsWith<IOException> { session.queryStatus() }.message)
        for (command in RealtimeCommand.entries) {
            assertEquals(reason, assertIs<RealtimeOutcome.Unavailable>(session.sendRealtime(command)).reason)
        }
        val stop = session.stop { error("Stop must not reserve the session during a lease") }
        assertEquals(reason, assertIs<RealtimeOutcome.Unavailable>(stop).reason)
        assertEquals(leasedSnapshot, session.state.value)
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

    @Test fun `queued status query checks lease availability after the preceding query`() =
        withSession { session, transport ->
            transport.autoStatus = false
            val active = async(start = CoroutineStart.UNDISPATCHED) { session.queryStatus() }
            assertEquals("?", transport.writes.receive())
            val lease = session.lease()

            val queued = async(start = CoroutineStart.UNDISPATCHED) {
                assertFailsWith<IOException> { session.queryStatus() }
            }
            assertFalse(queued.isCompleted)
            active.cancelAndJoin()

            assertEquals("Transport is reserved for a lease", queued.await().message)
            assertNull(transport.writes.tryReceive().getOrNull())
            lease.close()
            lease.awaitReleased()
        }

    @Test fun `acquisition reuses fresh Idle without requesting or waiting for another report`() =
        withSession { session, transport ->
            transport.autoStatus = false
            assertIs<RealtimeOutcome.Success>(session.sendRealtime(RealtimeCommand.STATUS_QUERY))
            assertEquals("?", transport.writes.receive())

            val lease = session.lease()
            assertNull(transport.writes.tryReceive().getOrNull())
            lease.close()
        }

    @Test fun `acquisition refuses non Idle without waiting for a later report`() = withSession { session, transport ->
        transport.emit("<Run>\r\n")
        session.state.first { it.status?.executionState == "Run" }

        withTimeout(250.milliseconds) {
            assertFailsWith<IOException> { session.lease() }
        }
        assertNull(transport.writes.tryReceive().getOrNull())
        assertTrue(session.state.value.normalCommandsSynchronized)
    }

    @Test fun `acquisition refuses stale Idle`() = withSession { session, transport ->
        delay(STATUS_MAX_AGE.toMillis().milliseconds + 20.milliseconds)
        assertFalse(session.state.value.isFresh())

        withTimeout(250.milliseconds) {
            assertFailsWith<IOException> { session.lease() }
        }
        assertNull(transport.writes.tryReceive().getOrNull())
    }

    @Test fun `acquisition times out behind an ongoing command exchange`() = withSession { session, transport ->
        val active = async(start = CoroutineStart.UNDISPATCHED) { session.executeLine("\$G") }
        assertEquals("\$G\n", transport.writes.receive())

        assertFailsWith<IOException> { session.lease(acquisitionTimeout = 100.milliseconds) }
        assertFalse(active.isCompleted)
        assertNull(transport.writes.tryReceive().getOrNull())
        transport.emit("ok\r\n")
        assertTrue(active.await().accepted)

        session.lease().close()
    }

    @Test fun `acquisition refuses an abandoned response until its acknowledgment is consumed`() =
        withSession { session, transport ->
            val active = async(start = CoroutineStart.UNDISPATCHED) { session.executeLine("\$G") }
            assertEquals("\$G\n", transport.writes.receive())
            active.cancelAndJoin()
            assertFalse(session.state.value.normalCommandsSynchronized)

            withTimeout(250.milliseconds) {
                assertFailsWith<IOException> { session.lease() }
            }
            assertNull(transport.writes.tryReceive().getOrNull())
            transport.emit("ok\r\n")
            session.state.first { it.normalCommandsSynchronized }
            session.lease().close()
        }

    @Test fun `acquisition refuses a partial line and lets the protocol reader finish it`() =
        withSession { session, transport ->
            val sequence = session.state.value.reportSequence
            transport.emit("<Idle>\r\n[partial")
            session.state.first { it.reportSequence > sequence }

            withTimeout(250.milliseconds) {
                assertFailsWith<IOException> { session.lease() }
            }
            transport.emit(" line]\r\n")
            session.state.first { it.lastMessage == "[partial line]" }
            session.lease().close()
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

    @Test fun `cancelling acquisition leaves the old response owned by its command`() =
        verifyCancelledAcquisitionKeepsCommandResponse()

    @RepeatedTest(100)
    fun `cancelling acquisition leaves the old response owned by its command 100 times`() =
        verifyCancelledAcquisitionKeepsCommandResponse()

    private fun verifyCancelledAcquisitionKeepsCommandResponse() = withSession { session, transport ->
        val active = async(start = CoroutineStart.UNDISPATCHED) { session.executeLine("\$G") }
        assertEquals("\$G\n", transport.writes.receive())
        val acquisition = async(start = CoroutineStart.UNDISPATCHED) { session.lease() }
        acquisition.cancelAndJoin()
        transport.emit("ok\r\n")
        assertTrue(active.await().accepted)
        assertEquals("Idle", session.queryStatus().executionState)
        assertEquals("?", transport.writes.receive())
    }

    @Test fun `close waits for an in flight write before cleanup and ordinary commands resume`() =
        withSession { session, transport ->
            val cleanupStarted = CompletableDeferred<Unit>()
            val lease = session.lease { cleanupStarted.complete(Unit) }
            val finishWrite = CompletableDeferred<Unit>()
            transport.onWrite = { if (it == "\u0001") finishWrite.await() }
            val rawWrite = async(start = CoroutineStart.UNDISPATCHED) {
                lease.write(byteArrayOf(1))
            }
            assertEquals("\u0001", transport.writes.receive())
            val realtime = async(start = CoroutineStart.UNDISPATCHED) { session.feedHold() }
            val released = async(start = CoroutineStart.UNDISPATCHED) { lease.awaitReleased() }
            lease.close()
            try {
                assertFalse(realtime.isCompleted)
                assertFailsWith<IOException> { session.executeLine("\$G") }
                assertNull(withTimeoutOrNull(200.milliseconds) { transport.writes.receive() })
                assertFalse(cleanupStarted.isCompleted)
                assertFalse(released.isCompleted)
            } finally {
                finishWrite.complete(Unit)
            }
            rawWrite.await()
            assertIs<RealtimeOutcome.Unavailable>(realtime.await())
            cleanupStarted.await()
            released.await()
            assertFailsWith<IOException> { lease.write(byteArrayOf(2)) }
            val ordinary = async(start = CoroutineStart.UNDISPATCHED) {
                session.executeLine("\$G")
            }
            assertEquals("\$G\n", transport.writes.receive())
            transport.emit("ok\r\n")
            assertTrue(ordinary.await().accepted)
        }

    @Test fun `cleanup can use the same exclusive lease and repeated close runs it once`() =
        withSession { session, transport ->
            val cleanupLease = CompletableDeferred<TransportLease>()
            val allowCleanup = CompletableDeferred<Unit>()
            val calls = AtomicInteger()
            val input = ByteArray(1)
            val bytesRead = CompletableDeferred<Int>()
            val lease = session.lease { activeLease ->
                calls.incrementAndGet()
                cleanupLease.complete(activeLease)
                allowCleanup.await()
                activeLease.write(byteArrayOf(6))
                bytesRead.complete(activeLease.read(input))
            }
            val released = async(start = CoroutineStart.UNDISPATCHED) { lease.awaitReleased() }

            lease.close()
            assertSame(lease, cleanupLease.await())
            lease.close()
            assertFalse(released.isCompleted)
            assertIs<RealtimeOutcome.Unavailable>(session.feedHold())
            transport.emit(byteArrayOf(0x15))
            allowCleanup.complete(Unit)

            assertEquals("\u0006", transport.writes.receive())
            assertEquals(1, bytesRead.await())
            assertContentEquals(byteArrayOf(0x15), input)
            released.await()
            lease.close()
            assertEquals(1, calls.get())
            assertFailsWith<IOException> { lease.read(ByteArray(1)) }
            assertEquals("Idle", session.queryStatus().executionState)
            assertEquals("?", transport.writes.receive())
        }

    @Test fun `return waits for lease I O still in flight after cleanup`() = withSession { session, transport ->
        val finishWrite = CompletableDeferred<Unit>()
        val cleanupFinished = CompletableDeferred<Unit>()
        transport.onWrite = { if (it == "\u0006") finishWrite.await() }
        val lease = session.lease { activeLease ->
            this@withSession.launch(start = CoroutineStart.UNDISPATCHED) { activeLease.write(byteArrayOf(6)) }
            cleanupFinished.complete(Unit)
        }
        val released = async(start = CoroutineStart.UNDISPATCHED) { lease.awaitReleased() }

        lease.close()
        assertEquals("\u0006", transport.writes.receive())
        cleanupFinished.await()
        try {
            assertIs<RealtimeOutcome.Unavailable>(session.reset())
            assertNull(withTimeoutOrNull(100.milliseconds) { released.await() })
        } finally {
            finishWrite.complete(Unit)
        }
        released.await()
        assertEquals("Idle", session.queryStatus().executionState)
        assertEquals("?", transport.writes.receive())
    }

    @Test fun `cleanup failure still revokes and returns the lease`() = withSession { session, transport ->
        val cleanupStarted = CompletableDeferred<Unit>()
        val lease = session.lease {
            cleanupStarted.complete(Unit)
            throw IllegalStateException("cleanup failed")
        }

        lease.close()
        lease.awaitReleased()
        assertTrue(cleanupStarted.isCompleted)
        assertFailsWith<IOException> { lease.write(byteArrayOf(0)) }
        assertEquals("Idle", session.queryStatus().executionState)
        assertEquals("?", transport.writes.receive())
    }

    @Test fun `cleanup throwing cancellation still returns the lease to an active session`() =
        withSession { session, transport ->
            val cleanupStarted = CompletableDeferred<Unit>()
            val lease = session.lease {
                cleanupStarted.complete(Unit)
                throw CancellationException("cleanup cancelled")
            }

            lease.close()
            lease.awaitReleased()

            assertTrue(cleanupStarted.isCompleted)
            assertFailsWith<IOException> { lease.write(byteArrayOf(0)) }
            assertEquals("Idle", session.queryStatus().executionState)
            assertEquals("?", transport.writes.receive())
        }

    @Test fun `close returns the lease without a cleanup callback`() = withSession { session, transport ->
        val lease = session.acquireTransportLease()

        lease.close()
        lease.awaitReleased()

        assertFailsWith<IOException> { lease.write(byteArrayOf(0)) }
        assertNull(transport.writes.tryReceive().getOrNull())
        assertEquals("Idle", session.queryStatus().executionState)
        assertEquals("?", transport.writes.receive())
    }

    @Test fun `session disposal cancels active cleanup and revokes the lease`() =
        withSession { session, transport ->
            val cleanupStarted = CompletableDeferred<Unit>()
            val cleanupStopped = CompletableDeferred<Unit>()
            val lease = session.lease {
                try {
                    cleanupStarted.complete(Unit)
                    awaitCancellation()
                } finally {
                    cleanupStopped.complete(Unit)
                }
            }
            lease.close()
            cleanupStarted.await()

            session.close()
            lease.awaitReleased()
            session.awaitClosed()

            assertTrue(transport.closed)
            assertTrue(cleanupStopped.isCompleted)
            assertFailsWith<IOException> { lease.read(ByteArray(1)) }
        }

    @Test fun `closing a disconnected lease returns the stream and the session detects failure`() =
        withSession { session, transport ->
            val lease = session.lease()
            transport.disconnect()
            assertEquals(-1, lease.read(ByteArray(1)))
            assertEquals(MachineSnapshot.Connection.CONNECTED, session.state.value.connection)

            lease.close()
            lease.awaitReleased()
            val failed = session.state.first { it.connection == MachineSnapshot.Connection.FAILED }
            session.awaitClosed()
            assertTrue(transport.closed)
            val commandFailure = assertFailsWith<IOException> { session.executeLine("\$G") }
            assertEquals("Session is FAILED", commandFailure.message)
            assertEquals(failed.failure, commandFailure.cause?.message)
            val status = assertIs<RealtimeOutcome.Unavailable>(session.sendRealtime(RealtimeCommand.STATUS_QUERY))
            assertEquals(commandFailure.message, status.reason)
            assertEquals(failed.failure, assertFailsWith<IOException> { status.getOrThrow() }.cause?.message)
        }

    @Test fun `disposing a live lease revokes its view`() = withSession { session, transport ->
        val lease = session.lease()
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
            val transport = InMemoryTransport(readPollTimeout = 20.milliseconds)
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
        cleanup: (suspend (TransportLease) -> Unit)? = null,
    ) = acquireTransportLease(acquisitionTimeout, cleanup)

}
