package no.grblcommander.machine.session

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import no.grblcommander.machine.session.MachineSnapshot.Connection
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class GrblMachineSessionRecoveryTest {
    private suspend fun connected(scope: CoroutineScope, transport: InMemoryTransport): GrblMachineSession {
        val session = GrblMachineSession(transport, scope, statusQueryTimeout = 1.seconds)
        session.connect()
        assertEquals("?", transport.writes.receive())
        return session
    }

    @Test fun `alarm retains connection code and operator-controlled recovery`() = runBlocking<Unit> {
        withTimeout(SESSION_TEST_TIMEOUT) {
            val transport = InMemoryTransport()
            val session = connected(this, transport)
            try {
                transport.emit("ALARM:4\n")
                session.state.first { it.alarmCode == 4 }
                assertEquals(Connection.CONNECTED, session.state.value.connection)
                assertNull(session.state.value.status) // stale Idle report invalidated
                assertNull(session.state.value.failure)
                assertTrue(transport.writes.tryReceive().isFailure) // no implicit unlock/home/reset
                transport.statusReport = "<Alarm|MPos:0,0,0>"
                assertEquals("Alarm", session.queryStatus().executionState)
                assertEquals("?", transport.writes.receive())
                val outcome = assertIs<RealtimeOutcome.Success>(session.feedHold())
                assertEquals("!", transport.writes.receive())
                assertEquals(session.state.value.status, outcome.status)
                assertEquals(session.state.value.reportSequence, outcome.reportSequence)
                assertEquals(session.normalCommandEpoch, outcome.epoch)
                val unlock = async { session.executeLine("\$X") }
                assertEquals("\$X\n", transport.writes.receive())
                transport.emit("ok\n")
                assertTrue(unlock.await().accepted)
                assertEquals(4, session.state.value.alarmCode) // ok is not confirmed state recovery
                transport.statusReport = "<Idle|MPos:0,0,0>"
                session.queryStatus()
                assertNull(session.state.value.alarmCode)
                assertFalse(transport.closed)
            } finally { session.close(); session.awaitClosed() }
        }
    }

    @Test fun `alarm abandons pending and queued lines and drains only the old acknowledgment`() = runBlocking<Unit> {
        withTimeout(SESSION_TEST_TIMEOUT) {
            for (lateResponse in listOf("ok\n", "error:9\n")) {
                supervisorScope {
                    val transport = InMemoryTransport()
                    val session = connected(this, transport)
                    try {
                        val first = async { session.executeLine("G4 P0") }
                        assertEquals("G4 P0\n", transport.writes.receive())
                        val queued = async { session.executeLine("\$I") }
                        yield()
                        transport.emit("ALARM:4\n")
                        assertFailsWith<CommandCorrelationException> { first.await() }
                        assertFailsWith<CommandCorrelationException> { queued.await() }
                        assertEquals(Connection.CONNECTED, session.state.value.connection)
                        assertFalse(session.state.value.normalCommandsSynchronized)
                        assertFailsWith<CommandCorrelationException> { session.executeLine("\$X") }
                        transport.statusReport = "<Alarm|MPos:0,0,0>"
                        session.queryStatus()
                        assertEquals("?", transport.writes.receive())
                        assertFalse(session.state.value.normalCommandsSynchronized)
                        session.sendRealtime(RealtimeCommand.FEED_HOLD)
                        assertEquals("!", transport.writes.receive())
                        assertTrue(transport.writes.tryReceive().isFailure)
                        transport.emit(lateResponse)
                        session.state.first { it.normalCommandsSynchronized }
                        val recovery = async { session.executeLine("\$X") }
                        assertEquals("\$X\n", transport.writes.receive())
                        assertFalse(recovery.isCompleted) // old acknowledgment did not satisfy recovery
                        transport.emit("ok\n")
                        assertTrue(recovery.await().accepted)
                        assertTrue(transport.writes.tryReceive().isFailure) // neither failed line replayed
                    } finally { session.close(); session.awaitClosed() }
                }
            }
        }
    }

    @Test fun `alarm before normal transmission does not create a phantom acknowledgment`() = runBlocking<Unit> {
        withTimeout(SESSION_TEST_TIMEOUT) {
            supervisorScope {
                val transport = InMemoryTransport()
                val session = connected(this, transport)
                val releaseWrite = CompletableDeferred<Unit>()
                transport.onWrite = { if (it == "!") releaseWrite.await() }
                try {
                    val hold = async { session.sendRealtime(RealtimeCommand.FEED_HOLD) }
                    assertEquals("!", transport.writes.receive())
                    val line = async { session.executeLine("\$I") }
                    yield()
                    transport.emit("ALARM:3\n")
                    session.state.first { it.alarmCode == 3 }
                    releaseWrite.complete(Unit)
                    hold.await()
                    assertFailsWith<CommandCorrelationException> { line.await() }
                    assertTrue(session.state.value.normalCommandsSynchronized)
                    assertTrue(transport.writes.tryReceive().isFailure)
                    val recovery = async { session.executeLine("\$X") }
                    assertEquals("\$X\n", transport.writes.receive())
                    transport.emit("ok\n")
                    assertTrue(recovery.await().accepted)
                } finally { session.close(); session.awaitClosed() }
            }
        }
    }

    @Test fun `Cycle Start checks the latest controller state after waiting for the writer`() = runBlocking<Unit> {
        withTimeout(SESSION_TEST_TIMEOUT) {
            val transport = InMemoryTransport()
            val session = connected(this, transport)
            val releaseWriter = CompletableDeferred<Unit>()
            transport.onWrite = { if (it == "!") releaseWriter.await() }
            try {
                val hold = launch { session.sendRealtime(RealtimeCommand.FEED_HOLD) }
                assertEquals("!", transport.writes.receive())
                transport.emit("<Hold:0>\n")
                session.state.first { it.status?.executionState == "Hold:0" }
                val start = async(start = CoroutineStart.UNDISPATCHED) { session.cycleStart() }
                transport.emit("<Hold:1>\n")
                session.state.first { it.status?.executionState == "Hold:1" }
                releaseWriter.complete(Unit)
                hold.join()

                assertIs<RealtimeOutcome.Unavailable>(start.await())
                assertIs<RealtimeOutcome.Unavailable>(session.sendRealtime(RealtimeCommand.CYCLE_START))
                assertTrue(transport.writes.tryReceive().isFailure)
                assertNull(session.state.value.lastRealtimeFailure)

                transport.emit("<Hold:0>\n")
                val ready = session.state.first { it.status?.executionState == "Hold:0" }
                val written = assertIs<RealtimeOutcome.Success>(session.cycleStart())
                assertEquals("~", transport.writes.receive())
                assertEquals(RealtimeOutcome.Success(ready.status, ready.reportSequence, ready.commandEpoch), written)
            } finally {
                releaseWriter.complete(Unit)
                session.close()
                session.awaitClosed()
            }
        }
    }

    @Test fun `cancelling a realtime writer wait sends nothing and preserves the old reply slot`() = runBlocking<Unit> {
        withTimeout(SESSION_TEST_TIMEOUT) {
            for (command in listOf(RealtimeCommand.STATUS_QUERY, RealtimeCommand.SOFT_RESET)) {
                supervisorScope {
                    val transport = InMemoryTransport()
                    val session = connected(this, transport)
                    val releaseWrite = CompletableDeferred<Unit>()
                    transport.onWrite = { if (it == "\$I\n") releaseWrite.await() }
                    try {
                        val line = async { session.executeLine("\$I") }
                        assertEquals("\$I\n", transport.writes.receive())
                        val realtime = launch(start = CoroutineStart.UNDISPATCHED) { session.sendRealtime(command) }
                        if (command == RealtimeCommand.SOFT_RESET) {
                            assertTrue(session.state.value.resetInProgress)
                            assertFalse(session.state.value.normalCommandsSynchronized)
                        }
                        realtime.cancelAndJoin()
                        assertEquals(Connection.CONNECTED, session.state.value.connection)
                        assertNull(session.state.value.lastRealtimeFailure)
                        releaseWrite.complete(Unit)
                        session.sendRealtime(RealtimeCommand.FEED_HOLD)
                        assertEquals("!", transport.writes.receive())
                        transport.emit("ok\n")
                        if (command == RealtimeCommand.SOFT_RESET) {
                            assertFailsWith<CommandCorrelationException> { line.await() }
                            session.state.first { it.normalCommandsSynchronized }
                        } else {
                            assertTrue(line.await().accepted)
                        }
                        assertTrue(transport.writes.tryReceive().isFailure)
                    } finally { session.close(); session.awaitClosed() }
                }
            }
        }
    }

    @Test fun `local realtime rejection does not break a pending normal command`() = runBlocking<Unit> {
        withTimeout(SESSION_TEST_TIMEOUT) {
            val transport = InMemoryTransport()
            val session = connected(this, transport)
            try {
                val line = async { session.executeLine("\$I") }
                assertEquals("\$I\n", transport.writes.receive())
                transport.localWriteFailure = IllegalArgumentException("local rejection")
                assertIs<RealtimeOutcome.Unavailable>(session.sendRealtime(RealtimeCommand.STATUS_QUERY))
                assertEquals(Connection.CONNECTED, session.state.value.connection)
                assertTrue(session.state.value.lastRealtimeFailure!!.contains("local rejection"))
                assertTrue(session.state.value.normalCommandsSynchronized)
                session.sendRealtime(RealtimeCommand.FEED_HOLD)
                assertEquals("!", transport.writes.receive())
                transport.emit("error:20\n")
                assertEquals(20, line.await().errorCode)
                val next = async { session.executeLine("\$G") }
                assertEquals("\$G\n", transport.writes.receive())
                transport.emit("ok\n")
                assertTrue(next.await().accepted)
            } finally { session.close(); session.awaitClosed() }
        }
    }

    @Test fun `transport loss while Stop waits for the writer retains failed session health`() = runBlocking<Unit> {
        withTimeout(SESSION_TEST_TIMEOUT) {
            val transport = InMemoryTransport().apply { statusReport = "<Idle|FW:grblHAL>" }
            val session = connected(this, transport)
            val releaseWriter = CompletableDeferred<Unit>()
            transport.onWrite = { if (it == "!") releaseWriter.await() }
            try {
                val hold = launch { session.sendRealtime(RealtimeCommand.FEED_HOLD) }
                assertEquals("!", transport.writes.receive())
                val stop = async(start = CoroutineStart.UNDISPATCHED) { session.stop() }
                transport.disconnect()
                session.state.first { it.connection == Connection.FAILED }
                releaseWriter.complete(Unit)
                hold.join()
                assertIs<RealtimeOutcome.Unavailable>(stop.await())
                assertEquals(Connection.FAILED, session.state.value.connection)
                assertFalse(session.state.value.normalCommandsSynchronized)
                assertTrue(transport.writes.tryReceive().isFailure)
            } finally {
                releaseWriter.complete(Unit)
                session.close()
                session.awaitClosed()
            }
        }
    }

    @Test fun `known unsent reset invalidates the old epoch and lets its old reply drain`() = runBlocking<Unit> {
        withTimeout(SESSION_TEST_TIMEOUT) {
            val transport = InMemoryTransport()
            val session = connected(this, transport)
            try {
                supervisorScope {
                    val epoch = session.normalCommandEpoch
                    val line = async { session.executeLine("\$I") }
                    assertEquals("\$I\n", transport.writes.receive())
                    transport.localWriteFailure = IllegalArgumentException("reset locally rejected")
                    assertIs<RealtimeOutcome.Unavailable>(session.reset())
                    assertFailsWith<CommandCorrelationException> { line.await() }
                    assertTrue(session.normalCommandEpoch > epoch)
                    assertFalse(session.state.value.resetRequired)
                    assertFalse(session.state.value.normalCommandsSynchronized)
                    transport.emit("ok\n")
                    session.state.first { it.normalCommandsSynchronized }
                    val next = async { session.executeLine("\$G") }
                    assertEquals("\$G\n", transport.writes.receive())
                    transport.emit("ok\n")
                    assertTrue(next.await().accepted)
                }
            } finally {
                session.close()
                session.awaitClosed()
            }
        }
    }

    @Test fun `local normal-command rejection sends nothing and does not lose correlation`() = runBlocking<Unit> {
        withTimeout(SESSION_TEST_TIMEOUT) {
            val transport = InMemoryTransport()
            val session = connected(this, transport)
            try {
                assertFailsWith<IllegalArgumentException> { session.executeLine("bad\nline") }
                transport.localWriteFailure = IllegalArgumentException("local argument rejection before IO")
                assertFailsWith<IllegalArgumentException> { session.executeLine("\$I") }
                assertEquals(Connection.CONNECTED, session.state.value.connection)
                assertTrue(session.state.value.normalCommandsSynchronized)
                assertTrue(transport.writes.tryReceive().isFailure)
                val line = async { session.executeLine("\$G") }
                assertEquals("\$G\n", transport.writes.receive())
                transport.emit("ok\n")
                assertTrue(line.await().accepted)
            } finally { session.close(); session.awaitClosed() }
        }
    }

    @Test fun `known unsent local rejection does not invalidate other queued lines`() = runBlocking<Unit> {
        withTimeout(SESSION_TEST_TIMEOUT) {
            supervisorScope {
                val transport = InMemoryTransport()
                val session = connected(this, transport)
                val releaseWrite = CompletableDeferred<Unit>()
                transport.onWrite = { if (it == "!") releaseWrite.await() }
                try {
                    val hold = async { session.sendRealtime(RealtimeCommand.FEED_HOLD) }
                    assertEquals("!", transport.writes.receive())
                    val rejected = async { session.executeLine("\$I") }
                    yield()
                    val queued = async { session.executeLine("\$G") }
                    yield()
                    transport.localWriteFailure = IllegalArgumentException("local rejection before IO")
                    releaseWrite.complete(Unit)
                    hold.await()
                    assertFailsWith<IllegalArgumentException> { rejected.await() }
                    assertEquals("\$G\n", transport.writes.receive())
                    transport.emit("ok\n")
                    assertTrue(queued.await().accepted)
                    assertTrue(session.state.value.normalCommandsSynchronized)
                } finally { session.close(); session.awaitClosed() }
            }
        }
    }

    @Test fun `uncertain realtime error or cancellation preserves further control without replay`() = runBlocking<Unit> {
        withTimeout(SESSION_TEST_TIMEOUT) {
            for (cancel in listOf(false, true)) {
                val transport = InMemoryTransport()
                val session = connected(this, transport)
                try {
                    val line = async { session.executeLine("\$I") }
                    assertEquals("\$I\n", transport.writes.receive())
                    transport.onWrite = { if (it == "?") {
                        if (cancel) awaitCancellation() else throw IOException("write outcome uncertain; connection usable")
                    } }
                    if (cancel) {
                        val realtime = launch { session.sendRealtime(RealtimeCommand.STATUS_QUERY) }
                        assertEquals("?", transport.writes.receive())
                        realtime.cancelAndJoin()
                    } else {
                        assertIs<RealtimeOutcome.Unconfirmed>(session.sendRealtime(RealtimeCommand.STATUS_QUERY))
                        assertEquals("?", transport.writes.receive())
                    }
                    assertEquals(Connection.CONNECTED, session.state.value.connection)
                    assertNull(session.state.value.failure)
                    assertTrue(session.state.value.lastRealtimeFailure!!.contains("unknown"))
                    assertTrue(session.state.value.normalCommandsSynchronized)
                    transport.onWrite = null
                    session.sendRealtime(RealtimeCommand.FEED_HOLD)
                    assertEquals("!", transport.writes.receive())
                    transport.emit("ok\n")
                    assertTrue(line.await().accepted)
                    assertTrue(transport.writes.tryReceive().isFailure)
                    assertFalse(transport.closed)
                } finally { session.close(); session.awaitClosed() }
            }
        }
    }

    @Test fun `genuine realtime transport loss terminates connection and fails pending lines`() = runBlocking<Unit> {
        withTimeout(SESSION_TEST_TIMEOUT) {
            supervisorScope {
                val transport = InMemoryTransport()
                val session = connected(this, transport)
                val line = async { session.executeLine("\$I") }
                assertEquals("\$I\n", transport.writes.receive())
                transport.writeFailure = true
                assertIs<RealtimeOutcome.Unconfirmed>(session.feedHold())
                assertFailsWith<IOException> { line.await() }
                session.awaitClosed()
                assertEquals(Connection.FAILED, session.state.value.connection)
                assertFalse(transport.isConnected)
                assertFailsWith<IOException> { session.queryStatus() }
            }
        }
    }

    @Test fun `missed status report does not prevent a later hold or status query`() = runBlocking<Unit> {
        withTimeout(SESSION_TEST_TIMEOUT) {
            val transport = InMemoryTransport()
            val session = GrblMachineSession(transport, this, statusQueryTimeout = 100.milliseconds)
            session.connect()
            assertEquals("?", transport.writes.receive())
            try {
                transport.autoStatus = false
                assertFailsWith<kotlinx.coroutines.TimeoutCancellationException> { session.queryStatus() }
                assertEquals("?", transport.writes.receive())
                assertEquals(Connection.CONNECTED, session.state.value.connection)
                session.sendRealtime(RealtimeCommand.FEED_HOLD)
                assertEquals("!", transport.writes.receive())
                transport.autoStatus = true
                assertEquals("Idle", session.queryStatus().executionState)
            } finally { session.close(); session.awaitClosed() }
        }
    }

    @Test fun `surplus ok lines remain in traffic without acknowledging future commands`() = runBlocking<Unit> {
        withTimeout(SESSION_TEST_TIMEOUT) {
            val transport = InMemoryTransport()
            val session = connected(this, transport)
            try {
                val epoch = session.normalCommandEpoch
                val sequence = session.state.value.reportSequence
                transport.emit("ok\nok\n<Idle>\n")
                val state = session.state.first { it.reportSequence > sequence }
                assertEquals(2, session.recentCommunication.count { it.text == "ok" })
                assertEquals(epoch, state.commandEpoch)
                assertTrue(state.normalCommandsSynchronized)
                assertFalse(state.resetRequired)
                val next = async { session.executeLine("G21") }
                assertEquals("G21\n", transport.writes.receive())
                assertFalse(next.isCompleted)
                transport.emit("error:20\n")
                assertEquals(20, next.await().errorCode)
            } finally { session.close(); session.awaitClosed() }
        }
    }

    @Test fun `unowned error blocks normal traffic and neither ok nor status resynchronizes it`() = runBlocking<Unit> {
        withTimeout(SESSION_TEST_TIMEOUT) {
            val transport = InMemoryTransport()
            val session = connected(this, transport)
            try {
                val sequence = session.state.value.reportSequence
                transport.emit("error:20\nok\n<Idle>\n")
                assertTrue(session.state.first { it.reportSequence > sequence }.resetRequired)
                assertEquals(Connection.CONNECTED, session.state.value.connection)
                assertFailsWith<CommandCorrelationException> { session.executeLine("\$I") }
                session.queryStatus()
                assertFalse(session.state.value.normalCommandsSynchronized)
                assertEquals("?", transport.writes.receive())
                session.sendRealtime(RealtimeCommand.FEED_HOLD)
                assertEquals("!", transport.writes.receive())
            } finally { session.close(); session.awaitClosed() }
        }
    }

    @Test fun `rejected status poll leaves a transmitted reset unconfirmed`() = runBlocking<Unit> {
        withTimeout(SESSION_TEST_TIMEOUT) {
            val transport = InMemoryTransport().apply { autoReset = false }
            val session = connected(this, transport)
            transport.onWrite = {
                if (it == "\u0018") transport.localWriteFailure = IllegalArgumentException("Status poll rejected")
            }
            try {
                assertIs<RealtimeOutcome.Unconfirmed>(session.reset())
                assertEquals("\u0018", transport.writes.receive())
                assertTrue(transport.writes.tryReceive().isFailure)
                assertTrue(session.state.value.resetRequired)
                assertFalse(session.state.value.normalCommandsSynchronized)
            } finally { session.close(); session.awaitClosed() }
        }
    }

    @Test fun `uncertain explicit reset requires recovery but retains the transport`() = runBlocking<Unit> {
        withTimeout(SESSION_TEST_TIMEOUT) {
            val transport = InMemoryTransport()
            val session = connected(this, transport)
            transport.onWrite = { throw IOException("reset may have arrived") }
            try {
                assertIs<RealtimeOutcome.Unconfirmed>(session.sendRealtime(RealtimeCommand.SOFT_RESET))
                assertEquals(Connection.CONNECTED, session.state.value.connection)
                assertTrue(session.state.value.resetRequired)
                assertFalse(session.state.value.normalCommandsSynchronized)
                transport.onWrite = null
                assertEquals("Idle", session.queryStatus().executionState)
                assertTrue(session.state.value.resetRequired)
                assertIs<RealtimeOutcome.Success>(session.reset())
                assertFalse(session.state.value.resetRequired)
            } finally { session.close(); session.awaitClosed() }
        }
    }
}
