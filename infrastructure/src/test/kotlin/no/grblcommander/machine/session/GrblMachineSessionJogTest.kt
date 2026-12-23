package no.grblcommander.machine.session

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class GrblMachineSessionJogTest {
    @Test fun `custom confirmation window accepts Idle beyond the default timeout`() = runBlocking<Unit> {
        withTimeout(SESSION_TEST_TIMEOUT) {
            val transport = InMemoryTransport()
            val session = GrblMachineSession(transport, this)
            try {
                identify(session, transport)
                transport.autoStatus = false
                transport.emit("<Jog|MPos:0,0,0>\n")
                session.state.first { it.status?.executionState == "Jog" }
                val cancel = async { session.jogCancel(confirmationTimeout = 2.seconds) }
                assertEquals(RealtimeCommand.JOG_CANCEL.encodeAsString(), transport.writes.receive())
                assertEquals("?", transport.writes.receive())
                delay(750.milliseconds)
                transport.emit("<Idle|MPos:0,0,0>\n")
                assertEquals("Idle", assertIs<RealtimeOutcome.Success>(cancel.await()).status?.executionState)
            } finally {
                session.close()
                session.awaitClosed()
            }
        }
    }

    @Test fun `writes one signed move and owns its ordinary acknowledgment`() = runBlocking<Unit> {
        withTimeout(SESSION_TEST_TIMEOUT) {
            val transport = InMemoryTransport()
            val session = GrblMachineSession(transport, this)
            try {
                identify(session, transport)
                val move = async { session.jog(JogRequest(JogRequest.Axis.X, -0.25, 100.0)) }
                assertEquals("\$J=G91 X-0.25 F100\n", transport.writes.receive())
                transport.emit("ok\n")
                assertTrue(move.await().accepted)
            } finally {
                session.close()
                session.awaitClosed()
            }
        }
    }

    @Test fun `extra axis words preserve signed distance and feed`() {
        for (axis in JogRequest.Axis.entries) {
            assertEquals("\$J=G91 ${axis.name}-1 F2", JogRequest(axis, -1.0, 2.0).command())
        }
        assertFailsWith<IllegalArgumentException> { JogRequest.Axis.valueOf("F") }
        assertFailsWith<IllegalArgumentException> { JogRequest.Axis.valueOf("A1 X") }
    }

    @Test fun `invalid JogRequest is rejected`() = runBlocking<Unit> {
        withTimeout(SESSION_TEST_TIMEOUT) {
            assertFailsWith<IllegalArgumentException> {
                JogRequest(JogRequest.Axis.X, 0.0, 10.0)
            }
        }
    }

    @Test fun `in-flight cancel fences before the writer and retains the original reply slot`() = runBlocking<Unit> {
        withTimeout(SESSION_TEST_TIMEOUT) {
            val transport = InMemoryTransport()
            val session = GrblMachineSession(transport, this)
            val finishWrite = CompletableDeferred<Unit>()
            try {
                identify(session, transport)
                transport.onWrite = { if (it.startsWith("\$J=")) finishWrite.await() }
                val request = JogRequest(JogRequest.Axis.Y, 1.0, 20.0)
                val jog = async { runCatching { session.jog(request) } }
                assertEquals("\$J=G91 Y1 F20\n", transport.writes.receive())
                val queued = async(start = CoroutineStart.UNDISPATCHED) { runCatching { session.executeLine("\$G") } }
                val cancel = async { session.jogCancel() }
                session.state.first { !it.normalCommandsSynchronized }
                assertEquals(RealtimeCommand.JOG_CANCEL.encodeAsString(),transport.writes.receive())
                finishWrite.complete(Unit)
                assertEquals("?", transport.writes.receive())
                assertIs<CommandCorrelationException>(jog.await().exceptionOrNull())
                assertIs<CommandCorrelationException>(queued.await().exceptionOrNull())
                val afterQuery = session.state.first { it.reportSequence > 2 }
                assertFalse(afterQuery.normalCommandsSynchronized)
                transport.emit("ok\n")
                session.state.first { it.normalCommandsSynchronized }
                assertIs<RealtimeOutcome.Success>(cancel.await())
                while (transport.writes.tryReceive().isSuccess) { /* drain status polls */ }
                val next = async { session.executeLine("\$G") }
                assertEquals("\$G\n", transport.writes.receive())
                transport.emit("error:20\n")
                assertEquals(20, next.await().errorCode)
            } finally {
                finishWrite.complete(Unit)
                session.close()
                session.awaitClosed()
            }
        }
    }

    @Test fun `known unsent jog cancels without disturbing another command`() = runBlocking<Unit> {
        withTimeout(SESSION_TEST_TIMEOUT) {
            val transport = InMemoryTransport()
            val session = GrblMachineSession(transport, this)
            try {
                identify(session, transport)
                val current = async { session.executeLine("\$G") }
                assertEquals("\$G\n", transport.writes.receive())
                val jog = async(start = CoroutineStart.UNDISPATCHED) {
                    runCatching { session.jog(JogRequest(JogRequest.Axis.X, 0.1, 10.0)) }
                }
                assertIs<RealtimeOutcome.Success>(session.jogCancel())
                assertEquals(RealtimeCommand.JOG_CANCEL.encodeAsString(),transport.writes.receive())
                assertEquals(RealtimeCommand.STATUS_QUERY.encodeAsString(),transport.writes.receive())
                transport.emit("ok\n")
                assertTrue(current.await().accepted)
                assertIs<CommandCorrelationException>(jog.await().exceptionOrNull())
                assertTrue(transport.writes.tryReceive().isFailure)
            } catch (e: Exception) {
                e.printStackTrace()
                throw e
            } finally {
                session.close()
                session.awaitClosed()
            }
        }
    }

    @Test fun `missing jog response keeps ordinary commands fenced despite Idle`() = runBlocking<Unit> {
        withTimeout(SESSION_TEST_TIMEOUT) {
            val transport = InMemoryTransport()
            val session = GrblMachineSession(transport, this)
            try {
                identify(session, transport)
                val jog = async { runCatching { session.jog(JogRequest(JogRequest.Axis.X, 1.0, 10.0)) } }
                assertEquals("\$J=G91 X1 F10\n", transport.writes.receive())
                assertIs<RealtimeOutcome.Success>(session.jogCancel())
                assertIs<CommandCorrelationException>(jog.await().exceptionOrNull())
                assertFalse(session.state.value.normalCommandsSynchronized)
                assertFailsWith<CommandCorrelationException> { session.executeLine("\$G") }
                transport.emit("ok\n<Idle|MPos:0,0,0>\n")
                session.state.first { it.normalCommandsSynchronized }
            } finally {
                session.close()
                session.awaitClosed()
            }
        }
    }

    @Test fun `stale cancel and a locally rejected cancel do not write the realtime byte`() = runBlocking<Unit> {
        withTimeout(SESSION_TEST_TIMEOUT) {
            val transport = InMemoryTransport()
            val session = GrblMachineSession(transport, this)
            try {
                identify(session, transport)
                val jog = async { session.jog(JogRequest(JogRequest.Axis.Z, 0.1, 10.0)) }
                assertEquals("\$J=G91 Z0.1 F10\n", transport.writes.receive())
                transport.emit("ok\n")
                assertTrue(jog.await().accepted)
                assertIs<RealtimeOutcome.Unavailable>(session.jogCancel(session.normalCommandEpoch - 1))
                assertTrue(transport.writes.tryReceive().isFailure)
                transport.localWriteFailure = IllegalArgumentException("writer rejected bytes locally")
                assertIs<RealtimeOutcome.Unavailable>(session.jogCancel())
                assertTrue(transport.writes.tryReceive().isFailure)
                assertFalse(session.state.value.resetRequired)
                assertIs<RealtimeOutcome.Success>(session.jogCancel())
                assertEquals(byteArrayOf(0x85.toByte()).decodeToString(), transport.writes.receive())
            } finally {
                session.close()
                session.awaitClosed()
            }
        }
    }

    @Test fun `an old Idle observation cannot reopen the fence when a jog reply arrives late`() = runBlocking<Unit> {
        withTimeout(SESSION_TEST_TIMEOUT) {
            val transport = InMemoryTransport()
            val session = GrblMachineSession(transport, this)
            try {
                identify(session, transport)
                val jog = async { runCatching { session.jog(JogRequest(JogRequest.Axis.X, 1.0, 10.0)) } }
                assertEquals("\$J=G91 X1 F10\n", transport.writes.receive())
                assertIs<RealtimeOutcome.Success>(session.jogCancel())
                assertEquals(RealtimeCommand.JOG_CANCEL.encodeAsString(),transport.writes.receive())
                assertEquals(RealtimeCommand.STATUS_QUERY.encodeAsString(),transport.writes.receive())
                assertIs<CommandCorrelationException>(jog.await().exceptionOrNull())
                val idleBeforeReply = session.state.value.reportSequence
                transport.autoStatus = false
                transport.emit("ok\n[MSG:Reply delivered]\n")
                session.state.first { it.lastMessage == "[MSG:Reply delivered]" }
                assertTrue(session.state.value.normalCommandsSynchronized)
                assertEquals(idleBeforeReply, session.state.value.reportSequence)
                val secondG = async { runCatching { session.executeLine("\$G") } }
                assertEquals("\$G\n", transport.writes.receive())
                transport.emit("error:20\n")
                assertEquals(20,secondG.await().getOrThrow().errorCode)
            } finally {
                session.close()
                session.awaitClosed()
            }
        }
    }

    private suspend fun identify(session: GrblMachineSession, transport: InMemoryTransport) {
        session.connect()
        assertEquals("?", transport.writes.receive())
        transport.emit("[FIRMWARE:grblHAL]\n[AXS:3:XYZ]\n<Idle|MPos:0,0,0>\n")
        session.state.first { it.reportSequence > 1 }
    }
}
