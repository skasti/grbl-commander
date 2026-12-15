package no.grblcommander.machine

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import no.grblcommander.filesystem.File
import no.grblcommander.filesystem.grbl.GrblFileSystem
import no.grblcommander.machine.session.CommandCorrelationException
import no.grblcommander.machine.session.CommunicationEvent
import no.grblcommander.machine.session.GrblMachineSession
import no.grblcommander.machine.session.MachineSnapshot.Connection
import no.grblcommander.machine.session.RealtimeCommand
import no.grblcommander.machine.session.RealtimeOutcome
import no.grblcommander.machine.transport.tcp.TcpTransport
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.ConnectException
import java.net.ServerSocket
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private val SIMULATOR_POLL_INTERVAL = 25.milliseconds

class GrblHalSimulatorTest {
    @TempDir lateinit var directory: Path

    private class Simulator(directory: Path, storage: Path? = null) : AutoCloseable {
        val port = ServerSocket(0).use { it.localPort }
        val log = directory.resolve("simulator.log")
        val process: Process = ProcessBuilder(buildList {
            addAll(listOf(System.getProperty("grblhal.simulator"), "-p", port.toString(), "-n"))
            if (storage != null) addAll(listOf("-d", storage.toString()))
        }).directory(directory.toFile())
            .redirectErrorStream(true)
            .redirectOutput(log.toFile())
            .start()

        suspend fun connect(scope: CoroutineScope): GrblMachineSession = withTimeout(10_000.milliseconds) {
            while (true) {
                check(process.isAlive) { "Simulator exited with ${process.exitValue()}" }
                val session = GrblMachineSession(
                    TcpTransport("127.0.0.1", port, connectTimeout = 500.milliseconds), scope,
                )
                try {
                    session.connect()
                    return@withTimeout session
                } catch (notListening: ConnectException) {
                    session.close()
                    session.awaitClosed()
                    delay(SIMULATOR_POLL_INTERVAL)
                } catch (error: Throwable) {
                    session.close()
                    withContext(NonCancellable) { session.awaitClosed() }
                    throw error
                }
            }
            @Suppress("UNREACHABLE_CODE") error("Unreachable")
        }

        override fun close() {
            // Upstream may not exit on SIGTERM; forced termination is bounded too.
            try {
                process.destroy()
                if (!process.waitFor(1, TimeUnit.SECONDS)) process.destroyForcibly()
                check(process.waitFor(3, TimeUnit.SECONDS)) { "Simulator did not terminate" }
            } finally {
                process.outputStream.close()
                process.inputStream.close()
                process.errorStream.close()
            }
        }
    }

    @Test fun `official simulator identification status non-motion commands and disconnect`() = runBlocking<Unit> {
        val simulator = Simulator(directory)
        var session: GrblMachineSession? = null
        try {
            withTimeout(20_000.milliseconds) {
                val connected = simulator.connect(this)
                session = connected
                assertEquals(Connection.CONNECTED, connected.state.value.connection)
                val identification = connected.executeLine("\$I")
                assertTrue(identification.accepted)
                assertTrue(identification.responseLines.any { it.startsWith("[VER:") })
                assertTrue(identification.responseLines.any { it == "[DRIVER:Simulator]" })
                val firmware = connected.firmwareInfo
                assertEquals("grblHAL", firmware.name)
                assertNotNull(firmware.version)
                assertTrue(firmware.options.isNotEmpty())
                val status = connected.queryStatus()
                assertTrue(status.executionState in setOf("Idle", "Alarm"))
                assertEquals(3, assertNotNull(status.machinePosition).size)
                assertNotNull(connected.state.value.reportedAt)
                val rejected = connected.executeLine("G999")
                assertFalse(rejected.accepted)
                assertNotNull(rejected.errorCode)
                assertEquals(Connection.CONNECTED, connected.state.value.connection)
                val modal = connected.executeLine("\$G")
                assertTrue(modal.accepted)
                assertTrue(modal.responseLines.any { it.startsWith("[GC:") })
                // Kill the actual peer and verify production EOF handling and observation health.
                simulator.close()
                connected.state.first { it.connection == Connection.FAILED }
                assertNotNull(connected.state.value.status)
            }
        } catch (error: Throwable) {
            throw AssertionError("Simulator test failed. Output:\n${Files.readString(simulator.log)}", error)
        } finally {
            withContext(NonCancellable) {
                try {
                    session?.close()
                    withTimeout(3_000.milliseconds) { session?.awaitClosed() }
                } finally { simulator.close() }
            }
            assertFalse(simulator.process.isAlive)
        }
    }

    @Test fun `official hard limit discards dwell response and recovers on same TCP session after reset`() = runBlocking<Unit> {
        val sessionScope = this
        val simulator = Simulator(directory)
        var session: GrblMachineSession? = null
        try {
            withTimeout(30_000.milliseconds) {
                supervisorScope {
                    val connected = simulator.connect(sessionScope)
                    session = connected
                    assertTrue(connected.executeLine("\$21=1").accepted) // isolated simulator NVS only
                    val dwell = async { connected.executeLine("G4 P60") } // non-motion pending operation
                    yield()
                    connected.queryStatus()
                    assertFalse(dwell.isCompleted)
                    simulator.process.outputStream.write('x'.code) // upstream simulator hardware-input toggle
                    simulator.process.outputStream.flush()
                    connected.state.first { it.alarmCode == 1 }
                    assertFailsWith<CommandCorrelationException> { dwell.await() }
                    assertEquals(Connection.CONNECTED, connected.state.value.connection)
                    assertTrue(connected.state.value.resetRequired)
                    assertFailsWith<CommandCorrelationException> { connected.executeLine("\$X") }
                    var sequence = connected.state.value.reportSequence
                    connected.sendRealtime(RealtimeCommand.STATUS_QUERY_ALL)
                    val blocking = connected.state.first { it.reportSequence > sequence && it.status?.blockingCriticalEvent == true }
                    assertEquals(1, blocking.status?.alarmCode)
                    simulator.process.outputStream.write('x'.code) // explicitly remove the simulated cause
                    simulator.process.outputStream.flush()
                    withTimeout(5_000.milliseconds) {
                        while (connected.queryStatus().fields["Pn"]?.contains('X') == true) delay(SIMULATOR_POLL_INTERVAL)
                    }
                    assertIs<RealtimeOutcome.Success>(connected.reset()) // same transport; no reconnect, replay, unlock or homing
                    assertEquals(Connection.CONNECTED, connected.state.value.connection)
                    assertTrue(connected.state.value.normalCommandsSynchronized)
                    assertFalse(connected.state.value.resetRequired)
                    sequence = connected.state.value.reportSequence
                    connected.sendRealtime(RealtimeCommand.STATUS_QUERY_ALL)
                    val retained = connected.state.first { it.reportSequence > sequence && it.status?.blockingCriticalEvent == false }
                    assertEquals(1, retained.status?.alarmCode) // core retains code after its blocking loop exits
                    assertFalse(retained.resetRequired)
                    assertTrue(connected.executeLine("\$X").accepted) // operator-requested second recovery step
                    assertEquals("Idle", connected.queryStatus().executionState)
                    val identification = connected.executeLine("\$I")
                    assertTrue(identification.accepted)
                    assertTrue(identification.responseLines.any { it.startsWith("[VER:") })
                    assertTrue(simulator.process.isAlive)
                }
            }
        } catch (error: Throwable) {
            throw AssertionError("Simulator alarm test failed. Output:\n${Files.readString(simulator.log)}", error)
        } finally {
            withContext(NonCancellable) {
                try {
                    session?.close()
                    withTimeout(3_000.milliseconds) { session?.awaitClosed() }
                } finally { simulator.close() }
            }
            assertFalse(simulator.process.isAlive)
        }
    }

    @Test fun `a long dwell keeps its acknowledgment until the controller replies`() = runBlocking<Unit> {
        Simulator(directory).use { simulator ->
            val session = simulator.connect(this)
            try {
                withTimeout(15.seconds) {
                    if (session.queryStatus().isAlarm) assertTrue(session.executeLine("\$X").accepted)
                    assertTrue(session.executeLine("G4 P6").accepted)
                    assertTrue(session.state.value.normalCommandsSynchronized)
                    assertTrue(session.executeLine("\$G").accepted)
                }
            } finally {
                session.close()
                withContext(NonCancellable) { session.awaitClosed() }
            }
        }
    }

    @Test fun `manual change resumes the pending line once`() = manualChange(abort = false)

    @Test fun `manual change Stop discards the pending line`() = manualChange(abort = true)

    private fun manualChange(abort: Boolean) = runBlocking<Unit> {
        Simulator(directory).use { simulator ->
            val session = simulator.connect(this)
            try {
                withTimeout(15.seconds) {
                    supervisorScope {
                        if (session.queryStatus().isAlarm) assertTrue(session.executeLine("\$X").accepted)
                        assertTrue(session.executeLine("G21").accepted)
                        assertTrue(session.executeLine("T1 M6").accepted)
                        val pending = async { session.executeLine("G20") }
                        session.communication.first { it.direction == CommunicationEvent.Direction.TX && it.text == "G20\n" }
                        session.sendRealtime(RealtimeCommand.STATUS_QUERY_ALL).getOrThrow()
                        val change = assertNotNull(session.state.first {
                            it.status?.fields?.get("FW") == "grblHAL" && it.toolChange != null
                        }.toolChange)
                        session.sendToolChange(change, RealtimeCommand.TOOL_ACK).getOrThrow()
                        assertEquals("Tool", session.queryStatus().executionState)
                        assertFalse(pending.isCompleted)
                        if (abort) {
                            session.stop().getOrThrow()
                            assertFailsWith<CommandCorrelationException> { pending.await() }
                        } else {
                            session.sendToolChange(change, RealtimeCommand.CYCLE_START).getOrThrow()
                            assertTrue(pending.await().accepted)
                        }
                        assertEquals("Idle", session.queryStatus().executionState)
                        val units = if (abort) " G21 " else " G20 "
                        assertTrue(session.executeLine("\$G").responseLines.any { units in it })
                        assertEquals(1, session.recentCommunication.count {
                            it.direction == CommunicationEvent.Direction.TX && it.text == "G20\n"
                        })
                    }
                }
            } finally {
                session.close()
                withContext(NonCancellable) { session.awaitClosed() }
            }
        }
    }

    @Test fun `official stop abandons the dwell reply and allows a fresh command without reset`() = runBlocking<Unit> {
        Simulator(directory).use { simulator ->
            val session = simulator.connect(this)
            try {
                withTimeout(10.seconds) {
                    supervisorScope {
                        if (session.queryStatus().isAlarm) assertTrue(session.executeLine("\$X").accepted)
                        val sequence = session.state.value.reportSequence
                        session.sendRealtime(RealtimeCommand.STATUS_QUERY_ALL)
                        session.state.first { it.reportSequence > sequence && it.status?.fields?.get("FW") == "grblHAL" }
                        val dwell = async { session.executeLine("G4 P60") }
                        session.communication.first { event ->
                            event.direction == CommunicationEvent.Direction.TX && event.text == "G4 P60\n"
                        }
                        session.queryStatus()
                        assertFalse(dwell.isCompleted)
                        val stopped = assertIs<RealtimeOutcome.Success>(session.stop())
                        assertEquals("Idle", stopped.status?.executionState)
                        assertFailsWith<CommandCorrelationException> { dwell.await() }
                        assertTrue(session.state.value.normalCommandsSynchronized)
                        val parser = session.executeLine("\$G")
                        assertTrue(parser.accepted)
                        assertTrue(parser.responseLines.any { it.startsWith("[GC:") })
                        assertTrue(session.recentCommunication.none {
                            it.direction == CommunicationEvent.Direction.TX && it.text == "0x18"
                        })
                    }
                }
            } finally {
                session.close()
                withContext(NonCancellable) { session.awaitClosed() }
            }
        }
    }

    @Test fun `official simulator browses PosixFs with the filesystem contract`() = runBlocking<Unit> {
        val storage = Files.createDirectory(directory.resolve("storage"))
        Files.createDirectory(storage.resolve("jobs"))
        Files.writeString(storage.resolve("notes.dat"), "abc")

        Simulator(directory, storage).use { simulator ->
            withTimeout(20.seconds) {
                val session = simulator.connect(this)
                try {
                    assertTrue(session.executeLine("\$I+").accepted)
                    assertTrue(session.executeLine("\$CWD=/jobs").accepted)
                    val roots = GrblFileSystem(session).discoverRoots()
                    val root = roots.single { it.name == "/" }
                    val notes = assertIs<File>(root.list().single())
                    assertEquals("notes.dat", notes.name)
                    assertEquals(3L, notes.size)
                    assertTrue("[CWD:/jobs]" in session.executeLine("\$PWD").responseLines)
                } finally {
                    session.close()
                    withContext(NonCancellable) { session.awaitClosed() }
                }
            }
        }
    }

    @Test fun `fixture reaps simulator when test body fails`() {
        val simulator = Simulator(directory)
        val expected = IllegalStateException("deliberate test body failure")
        val caught = kotlin.test.assertFailsWith<IllegalStateException> {
            simulator.use { throw expected }
        }
        assertTrue(caught === expected)
        assertFalse(simulator.process.isAlive)
    }
}
