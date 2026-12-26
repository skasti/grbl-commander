package no.grblcommander.machine.session

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import no.grblcommander.machine.protocol.Axis
import no.grblcommander.machine.protocol.GCodeParserState
import no.grblcommander.machine.protocol.WorkCoordinateSystem
import no.grblcommander.machine.session.MachineSnapshot.Connection
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private val fileListingLines = List(300) { index -> "[FILE:/program-$index.nc|SIZE:42]" }

class GrblMachineSessionTest {
    @Test fun `manual and late modal reports update observations independently of acknowledgment`() = runBlocking<Unit> {
        withTimeout(SESSION_TEST_TIMEOUT) {
            val transport = InMemoryTransport()
            val session = connected(this, transport)
            try {
                val before = session.state.value
                val query = async { session.executeLine("\$G") }
                assertEquals("\$G\n", transport.writes.receive())
                val line = "[GC:G0 G54 G17 G21 G90 G94 M5 M9 T0 F0 S0]"
                transport.emit("$line\n")
                val observed = session.state.first { it.parserState.plane == GCodeParserState.Plane.XY }
                assertEquals(WorkCoordinateSystem.G54, observed.parserState.activeWorkCoordinateSystem)
                assertEquals(before.reportedAt, observed.reportedAt)
                assertEquals(before.reportSequence, observed.reportSequence)
                assertFalse(query.isCompleted)
                transport.emit("error:20\n")
                val reply = query.await()
                assertEquals(20, reply.errorCode)
                assertEquals(listOf(line), reply.responseLines)
                assertEquals(observed.parserState, session.state.value.parserState)

                transport.emit("[GC:G55 G20]\n")
                val late = session.state.first { it.parserState.units == GCodeParserState.Units.INCHES }
                assertEquals(WorkCoordinateSystem.G55, late.parserState.activeWorkCoordinateSystem)
                assertEquals(GCodeParserState.Plane.XY, late.parserState.plane)
                assertEquals(before.reportSequence, late.reportSequence)
            } finally { session.close(); session.awaitClosed() }
        }
    }

    @Test fun `modal and realtime WCS follow receipt order and invalidate derived positions`() = runBlocking<Unit> {
        withTimeout(SESSION_TEST_TIMEOUT) {
            val transport = InMemoryTransport()
            val session = connected(this, transport)
            try {
                transport.emit("[GC:G55 G21]\n")
                session.state.first { it.parserState.activeWorkCoordinateSystem == WorkCoordinateSystem.G55 }
                transport.statusReport = "<Idle|MPos:2,3|WCO:1,1>"
                session.queryStatus()
                assertEquals(WorkCoordinateSystem.G55, session.state.value.parserState.activeWorkCoordinateSystem)
                transport.emit("[GC:G55 G20]\n")
                val same = session.state.first { it.parserState.units == GCodeParserState.Units.INCHES }
                assertEquals(listOf(1.0, 2.0), same.status?.workPosition?.values)
                transport.emit("[GC:G59.1]\n")
                val changed = session.state.first { it.parserState.activeWorkCoordinateSystem == WorkCoordinateSystem.G59_1 }
                val status = assertNotNull(changed.status)
                assertEquals(listOf(2.0, 3.0), status.machinePosition.values)
                assertTrue(status.workCoordinateOffset.isEmpty())
                assertTrue(status.workPosition.isEmpty())
                assertEquals(same.status?.fields, status.fields)
                transport.statusReport = "<Idle|WPos:1,2|WCS:G56|WCO:2,3>"
                assertEquals(listOf(3.0, 5.0), session.queryStatus().machinePosition.values)
                assertEquals(WorkCoordinateSystem.G56, session.state.value.parserState.activeWorkCoordinateSystem)
                transport.emit("[GC:G54]\n")
                val next = session.state.first { it.parserState.activeWorkCoordinateSystem == WorkCoordinateSystem.G54 }
                assertTrue(next.status?.machinePosition?.isEmpty() == true)
                assertEquals(listOf(1.0, 2.0), next.status.workPosition.values)
            } finally { session.close(); session.awaitClosed() }
        }
    }

    @Test fun `coordinates use current positions and independently retained context`() = runBlocking<Unit> {
        withTimeout(SESSION_TEST_TIMEOUT) {
            val transport = InMemoryTransport()
            val session = connected(this, transport)
            suspend fun report(fields: String) = transport.run {
                statusReport = "<Idle|$fields>"
                session.queryStatus()
            }
            try {
                assertTrue(session.state.value.status?.workPosition?.isEmpty() == true)
                val first = report("MPos:5,3,2,90|WCO:2,-1,0,30|WCS:G54")
                assertEquals(listOf(3.0, 4.0, 2.0, 60.0), first.workPosition.values)
                val next = report("WPos:4,5,6,10")
                assertEquals(listOf(6.0, 4.0, 6.0, 40.0), next.machinePosition.values)
                assertEquals(WorkCoordinateSystem.G54, session.state.value.parserState.activeWorkCoordinateSystem)
                assertEquals(setOf("WPos"), next.fields.keys)
                assertTrue(report("WCO:1,2,3,4").machinePosition.isEmpty())
                assertEquals(listOf(0.0, 0.0, 0.0, 0.0), report("MPos:1,2,3,4|WCS:G54").workPosition.values)
                val changed = report("WCS:G59.1|MPos:1,2,3,4")
                assertEquals(WorkCoordinateSystem.G59_1, session.state.value.parserState.activeWorkCoordinateSystem)
                assertTrue(changed.workCoordinateOffset.isEmpty())
                assertTrue(changed.workPosition.isEmpty())
                val switched = report("MPos:5,7|WCO:2,3|WCS:G55")
                assertEquals(WorkCoordinateSystem.G55, session.state.value.parserState.activeWorkCoordinateSystem)
                assertEquals(listOf(3.0, 4.0), switched.workPosition.values)
                assertTrue(report("MPos:5,7|WCS:G99").workCoordinateOffset.isEmpty())
                assertEquals(null, session.state.value.parserState.activeWorkCoordinateSystem)
                val both = report("MPos:1,2|WPos:3,4|WCO:0,0")
                assertEquals(listOf(3.0, 4.0), both.workPosition.values)
                assertEquals(listOf(1.0, 2.0), both.machinePosition.values)
                assertTrue(report("MPos:1,2,3").workPosition.isEmpty())
                assertTrue(report("MPos:1,2").workPosition.isEmpty())
                report("WCO:1,2|D:0")
                assertTrue(report("MPos:1,2|D:1").workPosition.isEmpty())
                report("WCO:1,2")
                val invalid = report("WPos:1,2|WCO:NaN,0")
                assertEquals(listOf(1.0, 2.0), invalid.workPosition.values)
                assertTrue(invalid.machinePosition.isEmpty())
                assertTrue(report("WPos:1,2").machinePosition.isEmpty())
            } finally { session.close(); session.awaitClosed() }
        }
    }

    @Test fun `reset and replacement sessions discard coordinate context`() = runBlocking<Unit> {
        withTimeout(SESSION_TEST_TIMEOUT) {
            val transport = InMemoryTransport()
            val session = connected(this, transport)
            try {
                transport.emit("[AXS:3:XYZ]\n")
                transport.statusReport = "<Idle|MPos:1,2,3|WCO:1,2,3|WCS:G55>"
                assertEquals(0.0, session.queryStatus().workPosition[Axis.X])
                transport.statusReport = "<Idle|MPos:1,2,3>"
                transport.emit("[GC:G55 G21]\n")
                session.state.first { it.parserState.units != null }
                assertIs<RealtimeOutcome.Success>(session.reset())
                assertEquals(GCodeParserState(), session.state.value.parserState)
                val reset = assertNotNull(session.state.value.status)
                assertEquals(null, reset.workPosition[Axis.X])
                transport.statusReport = "<Idle|MPos:1,2,3|WCO:1,2,3|WCS:G56>"
                assertEquals(0.0, session.queryStatus().workPosition[Axis.X])
            } finally { session.close(); session.awaitClosed() }
            val replacement = connected(this, InMemoryTransport())
            try {
                assertEquals(GCodeParserState(), replacement.state.value.parserState)
                val status = assertNotNull(replacement.state.value.status)
                assertEquals(null, status.machinePosition[Axis.X])
                assertTrue(status.workPosition.isEmpty())
            } finally { replacement.close(); replacement.awaitClosed() }
        }
    }

    @Test fun `session timeouts must be finite and positive`() = runBlocking {
        for (invalid in listOf(Duration.ZERO, -1.milliseconds, Duration.INFINITE)) {
            assertFailsWith<IllegalArgumentException> {
                GrblMachineSession(InMemoryTransport(), this, handshakeTimeout = invalid)
            }
            assertFailsWith<IllegalArgumentException> {
                GrblMachineSession(InMemoryTransport(), this, statusQueryTimeout = invalid)
            }
        }
    }

    private suspend fun connected(scope: CoroutineScope, transport: InMemoryTransport): GrblMachineSession {
        val session = GrblMachineSession(transport, scope, statusQueryTimeout = 1.seconds)
        session.connect()
        assertEquals("?", transport.writes.receive())
        return session
    }

    @Test fun `line observation time follows the reported line`() = runBlocking<Unit> {
        withTimeout(SESSION_TEST_TIMEOUT) {
            val transport = InMemoryTransport()
            val session = connected(this, transport)
            suspend fun report(fields: String): MachineSnapshot {
                val previous = session.state.value.reportSequence
                transport.emit("<Run$fields>\n")
                return session.state.first { it.reportSequence > previous }
            }
            try {
                val first = report("|Ln:7")
                assertEquals(assertNotNull(first.reportedAt), first.executingLineChangedAt)
                assertEquals(first.executingLineChangedAt, report("|Ln:7").executingLineChangedAt)
                val changed = report("|Ln:9")
                assertEquals(changed.reportedAt, changed.executingLineChangedAt)
                assertEquals(null, report("|Ln:x").executingLineChangedAt)
                assertEquals(null, report("").executingLineChangedAt)
                val restored = report("|Ln:9")
                assertEquals(restored.reportedAt, restored.executingLineChangedAt)
            } finally { session.close(); session.awaitClosed() }
            assertEquals(null, session.state.value.executingLineChangedAt)
        }
    }

    @Test fun `handshake status identification and rejection preserve acknowledgment semantics`() = runBlocking<Unit> {
        withTimeout(SESSION_TEST_TIMEOUT) {
            val transport = InMemoryTransport()
            val session = connected(this, transport)
            try {
                val sent = CompletableDeferred<Unit>()
                val finishWrite = CompletableDeferred<Unit>()
                transport.onWrite = { if (it == "\$I\n") finishWrite.await() }
                val identification = async {
                    session.executeLine("\$I", session.normalCommandEpoch, onSent = { sent.complete(Unit) })
                }
                assertEquals("\$I\n", transport.writes.receive())
                assertFalse(sent.isCompleted)
                finishWrite.complete(Unit)
                sent.await()
                assertFalse(identification.isCompleted)
                transport.emit("[VER:1.1f:grblHAL]\r\n[OPT:VN,35,1024]\r\nok\r\n")
                assertEquals(listOf("[VER:1.1f:grblHAL]", "[OPT:VN,35,1024]"), identification.await().responseLines)
                val rejected = async { session.executeLine("INVALID") }
                assertEquals("INVALID\n", transport.writes.receive())
                transport.emit("error:20\r\n")
                assertEquals(20, rejected.await().errorCode)
                assertEquals(Connection.CONNECTED, session.state.value.connection)
                assertEquals("Idle", session.queryStatus().executionState)
                assertNotNull(session.state.value.reportedAt)
                // Acknowledgment does not infer Run, Idle or execution completion.
                assertEquals("Idle", session.state.value.status?.executionState)
            } finally { session.close(); session.awaitClosed() }
        }
    }

    @Test fun `only the next G-code request clears a rejection and waits for a separate ok`() = runBlocking<Unit> {
        withTimeout(SESSION_TEST_TIMEOUT) {
            val transport = InMemoryTransport()
            val session = connected(this, transport)
            try {
                val bad = async { session.executeLine("G11F500") }
                assertEquals("G11F500\n", transport.writes.receive())
                transport.emit("error:20\n")
                assertEquals(20, bad.await().errorCode)
                session.queryStatus()
                assertEquals("?", transport.writes.receive())
                assertTrue(transport.writes.tryReceive().isFailure)

                var sent = 0
                val next = async { session.executeLine("G90", session.normalCommandEpoch, onSent = { sent++ }) }
                assertEquals("\n", transport.writes.receive())
                assertEquals(0, sent)
                assertTrue(transport.writes.tryReceive().isFailure)
                transport.emit("[MSG:Clear]\nok\n")
                assertEquals("G90\n", transport.writes.receive())
                assertFalse(next.isCompleted)
                transport.emit("ok\n")
                val reply = next.await()
                assertTrue(reply.accepted)
                assertTrue(reply.responseLines.isEmpty())
                assertEquals(1, sent)
            } finally { session.close(); session.awaitClosed() }
        }
    }

    @Test fun `failed error clearing leaves the requested line unsent and allows an explicit blank`() = runBlocking<Unit> {
        withTimeout(SESSION_TEST_TIMEOUT) {
            val transport = InMemoryTransport()
            val session = connected(this, transport)
            try {
                val home = async { session.executeLine("\$H") }
                assertEquals("\$H\n", transport.writes.receive())
                transport.emit("error:5\n")
                assertEquals(5, home.await().errorCode)
                val next = async { assertFailsWith<IOException> { session.executeLine("G90") } }
                assertEquals("\n", transport.writes.receive())
                transport.emit("error:20\n")
                next.await()
                val blank = async { session.executeLine("") }
                assertEquals("\n", transport.writes.receive())
                transport.emit("ok\n")
                assertTrue(blank.await().accepted)
                assertTrue(transport.writes.tryReceive().isFailure)
            } finally { session.close(); session.awaitClosed() }
        }
    }

    @Test fun `large file listing completes in order and keeps normal commands synchronized`() = runBlocking<Unit> {
        withTimeout(SESSION_TEST_TIMEOUT) {
            val transport = InMemoryTransport()
            val session = connected(this, transport)
            try {
                val epoch = session.normalCommandEpoch
                val listing = async { session.executeLine("\$F+") }
                assertEquals("\$F+\n", transport.writes.receive())
                transport.emit(fileListingLines.joinToString("\n", postfix = "\nok\n"))

                val acknowledgment = listing.await()
                assertTrue(acknowledgment.accepted)
                assertEquals(fileListingLines, acknowledgment.responseLines)
                assertTrue(session.state.value.normalCommandsSynchronized)
                assertEquals(epoch, session.normalCommandEpoch)

                val next = async { session.executeLine("\$G") }
                assertEquals("\$G\n", transport.writes.receive())
                transport.emit("[GC:G0 G54]\nok\n")
                val nextAcknowledgment = next.await()
                assertTrue(nextAcknowledgment.accepted)
                assertEquals(listOf("[GC:G0 G54]"), nextAcknowledgment.responseLines)
            } finally { session.close(); session.awaitClosed() }
        }
    }

    @Test fun `realtime traffic bypasses queued lines and outstanding acknowledgment`() = runBlocking<Unit> {
        withTimeout(SESSION_TEST_TIMEOUT) {
            val transport = InMemoryTransport()
            val session = connected(this, transport)
            try {
                val first = async { session.executeLine("G4 P0") }
                assertEquals("G4 P0\n", transport.writes.receive())
                val second = async { session.executeLine("\$I") }
                yield()
                session.sendRealtime(RealtimeCommand.FEED_HOLD)
                assertEquals("!", transport.writes.receive())
                val status = async { session.queryStatus() }
                assertEquals("?", transport.writes.receive())
                assertEquals("Idle", status.await().executionState)
                assertFalse(first.isCompleted)
                assertFalse(second.isCompleted)
                transport.emit("ok\n")
                assertTrue(first.await().accepted)
                assertEquals("\$I\n", transport.writes.receive())
                transport.emit("[VER:test]\nok\n")
                assertEquals(listOf("[VER:test]"), second.await().responseLines)
            } finally { session.close(); session.awaitClosed() }
        }
    }

    @Test fun `disconnect fails admitted and queued commands without replay`() = runBlocking<Unit> {
        withTimeout(SESSION_TEST_TIMEOUT) {
            supervisorScope {
                val transport = InMemoryTransport()
                val session = connected(this, transport)
                val first = async { session.executeLine("G4 P0") }
                assertEquals("G4 P0\n", transport.writes.receive())
                val second = async { session.executeLine("\$I") }
                transport.disconnect()
                assertFailsWith<IOException> { first.await() }
                assertFailsWith<IOException> { second.await() }
                session.awaitClosed()
                assertEquals(Connection.FAILED, session.state.value.connection)
                assertNotNull(session.state.value.status) // retained observation, explicitly not live
                assertTrue(transport.writes.tryReceive().isFailure)
                assertFailsWith<IllegalStateException> { session.connect() }
                session.close()
                assertEquals(Connection.FAILED, session.state.value.connection)
            }
        }
    }

    @Test fun `cancelled queued command sends nothing and keeps healthy session`() = runBlocking<Unit> {
        withTimeout(SESSION_TEST_TIMEOUT) {
            val transport = InMemoryTransport()
            val session = connected(this, transport)
            try {
                val first = async { session.executeLine("\$I") }
                assertEquals("\$I\n", transport.writes.receive())
                val queued = launch { session.executeLine("G4 P0") }
                yield()
                queued.cancelAndJoin()
                transport.emit("ok\n")
                assertTrue(first.await().accepted)
                assertEquals(Connection.CONNECTED, session.state.value.connection)
                assertTrue(transport.writes.tryReceive().isFailure)
            } finally { session.close(); session.awaitClosed() }
        }
    }

    @Test fun `admitted cancellation drains its response without closing realtime access`() = runBlocking<Unit> {
        withTimeout(SESSION_TEST_TIMEOUT) {
            val transport = InMemoryTransport()
            val session = connected(this, transport)
            val admitted = launch { session.executeLine("\$I") }
            assertEquals("\$I\n", transport.writes.receive())
            try {
                admitted.cancelAndJoin()
                assertEquals(Connection.CONNECTED, session.state.value.connection)
                assertFalse(session.state.value.normalCommandsSynchronized)
                assertFalse(transport.closed)
                assertFailsWith<CommandCorrelationException> { session.executeLine("G4 P0") }
                session.sendRealtime(RealtimeCommand.FEED_HOLD)
                assertEquals("!", transport.writes.receive())
                transport.emit("ok\n")
                session.state.first { it.normalCommandsSynchronized }
            } finally { session.close(); session.awaitClosed() }
        }
    }

    @Test fun `large file listing cancelled before acknowledgment and drains a late error`() = runBlocking<Unit> {
        withTimeout(SESSION_TEST_TIMEOUT) {
            val transport = InMemoryTransport()
            val session = connected(this, transport)
            try {
                transport.onWrite = { command ->
                    if (command == "\$F+\n") transport.emit(fileListingLines.joinToString("\n", postfix = "\n"))
                }
                val listing = async { session.executeLine("\$F+") }
                session.state.first { it.lastMessage == fileListingLines.last() }
                listing.cancelAndJoin()
                assertEquals("\$F+\n", transport.writes.receive())
                assertEquals(fileListingLines.last(), session.state.value.lastMessage)
                assertEquals(Connection.CONNECTED, session.state.value.connection)
                assertFalse(session.state.value.normalCommandsSynchronized)
                assertFailsWith<CommandCorrelationException> { session.executeLine("\$G") }
                assertEquals("Idle", session.queryStatus().executionState)
                assertFalse(session.state.value.normalCommandsSynchronized) // status is not an acknowledgment
                assertEquals("?", transport.writes.receive())
                assertIs<RealtimeOutcome.Success>(session.feedHold())
                assertEquals("!", transport.writes.receive())
                transport.emit("error:9\n")
                session.state.first { it.normalCommandsSynchronized }
            } finally { session.close(); session.awaitClosed() }
        }
    }

    @Test fun `handshake timeout disposes reader and transport`() = runBlocking<Unit> {
        withTimeout(SESSION_TEST_TIMEOUT) {
            val transport = InMemoryTransport().apply { autoStatus = false }
            val session = GrblMachineSession(transport, this, handshakeTimeout = 30.milliseconds)
            assertFailsWith<TimeoutCancellationException> { session.connect() }
            session.awaitClosed()
            assertTrue(transport.closed)
        }
    }

    @Test fun `external restart requires explicit recovery without closing the transport`() = runBlocking<Unit> {
        withTimeout(SESSION_TEST_TIMEOUT) {
            val transport = InMemoryTransport()
            val session = connected(this, transport)
            try {
                transport.emit("GrblHAL 1.1f ['$' for help]\n")
                session.state.first { it.resetRequired }
                assertEquals(Connection.CONNECTED, session.state.value.connection)
                assertFalse(transport.closed)
                assertFailsWith<CommandCorrelationException> { session.executeLine("\$I") }
                session.sendRealtime(RealtimeCommand.SOFT_RESET)
                assertEquals(Connection.CONNECTED, session.state.value.connection)
                assertTrue(session.state.value.normalCommandsSynchronized)
                assertFalse(session.state.value.resetRequired)
                assertEquals(1, transport.connectCount)
            } finally { session.close(); session.awaitClosed() }
        }
    }

    @Test fun `parent cancellation and explicit close dispose all owned work`() = runBlocking<Unit> {
        withTimeout(SESSION_TEST_TIMEOUT) {
            val parent = SupervisorJob()
            val transport = InMemoryTransport()
            val session = connected(CoroutineScope(coroutineContext + parent), transport)
            parent.cancelAndJoin()
            session.awaitClosed()
            assertTrue(transport.closed)
            assertTrue(session.state.value.connection in setOf(Connection.CLOSED, Connection.FAILED))
            session.close()
            session.close()
        }
    }

    @Test fun `startup diagnostics precede readiness without being command responses`() = runBlocking<Unit> {
        withTimeout(SESSION_TEST_TIMEOUT) {
            val transport = InMemoryTransport().apply { autoStatus = false }
            val session = GrblMachineSession(transport, this)
            try {
                val connection = async { session.connect() }
                assertEquals("?", transport.writes.receive())
                transport.emit("error:7\r\nGrblHAL 1.1f ['$' for help]\r\nALARM:1\r\nok\r\n<Alarm|MPos:0,0,0>\r\n")
                connection.await()
                assertEquals(Connection.CONNECTED, session.state.value.connection)
                assertEquals("Alarm", session.state.value.status?.executionState)
            } finally { session.close(); session.awaitClosed() }
        }
    }

    @Test fun `startup invalidates a report received during the handshake write`() = runBlocking<Unit> {
        withTimeout(SESSION_TEST_TIMEOUT) {
            val transport = InMemoryTransport().apply { autoStatus = false }
            val releaseWrite = CompletableDeferred<Unit>()
            var firstWrite = true
            transport.onWrite = {
                if (firstWrite) {
                    firstWrite = false
                    releaseWrite.await()
                }
            }
            val session = GrblMachineSession(transport, this)
            try {
                val connection = async { session.connect() }
                assertEquals("?", transport.writes.receive())
                transport.emit("<Idle|MPos:0,0,0>\n")
                session.state.first { it.reportSequence == 1L }
                transport.emit("GrblHAL 1.1f ['$' for help]\n")
                session.state.first { it.lastMessage?.startsWith("GrblHAL") == true }
                releaseWrite.complete(Unit)
                assertEquals("?", transport.writes.receive())
                assertFalse(connection.isCompleted)
                transport.emit("<Idle|MPos:1,2,3>\n")
                connection.await()
                assertEquals(listOf(1.0, 2.0, 3.0), session.state.value.status?.machinePosition?.values)
            } finally { session.close(); session.awaitClosed() }
        }
    }

    @Test fun `explicit close rejects both admitted and queued work`() = runBlocking<Unit> {
        withTimeout(SESSION_TEST_TIMEOUT) {
            supervisorScope {
                val transport = InMemoryTransport()
                val session = connected(this, transport)
                val admitted = async { session.executeLine("\$I") }
                assertEquals("\$I\n", transport.writes.receive())
                val queued = async { session.executeLine("\$G") }
                yield()
                session.close()
                assertFailsWith<IOException> { admitted.await() }
                assertFailsWith<IOException> { queued.await() }
                session.awaitClosed()
                assertEquals(Connection.CLOSED, session.state.value.connection)
                assertTrue(transport.writes.tryReceive().isFailure)
            }
        }
    }

    @Test fun `write errors terminate session`() = runBlocking<Unit> {
        val transport = InMemoryTransport()
        val session = connected(this, transport)
        transport.writeFailure = true
        assertFailsWith<IOException> { session.executeLine("\$I") }
        session.awaitClosed()
        assertEquals(Connection.FAILED, session.state.value.connection)
    }
}
