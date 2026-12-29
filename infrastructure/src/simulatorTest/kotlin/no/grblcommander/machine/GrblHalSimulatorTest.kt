package no.grblcommander.machine

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import no.grblcommander.filesystem.File
import no.grblcommander.filesystem.grbl.GrblFileSystem
import no.grblcommander.machine.protocol.Axis
import no.grblcommander.machine.session.CommandCorrelationException
import no.grblcommander.machine.session.CommunicationEvent
import no.grblcommander.machine.session.GrblMachineSession
import no.grblcommander.machine.session.JogRequest
import no.grblcommander.machine.session.MachineSnapshot.Connection
import no.grblcommander.machine.session.RealtimeCommand
import no.grblcommander.machine.session.RealtimeOutcome
import no.grblcommander.machine.settings.SettingDataType
import no.grblcommander.machine.transport.tcp.TcpTransport
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir

private val SIMULATOR_POLL_INTERVAL = 25.milliseconds
private val JOG_STATUS_INTERVAL = 200.milliseconds

class GrblHalSimulatorTest {
    @TempDir lateinit var directory: Path

    private suspend fun Simulator.connect(scope: CoroutineScope): GrblMachineSession = connectWhenReady {
        val session = GrblMachineSession(TcpTransport("127.0.0.1", port, connectTimeout = 500.milliseconds), scope)
        try {
            session.connect()
            session
        } catch (error: Throwable) {
            session.close()
            withContext(NonCancellable) { session.awaitClosed() }
            throw error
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
                assertEquals(3, status.machinePosition.size)
                assertNotNull(connected.state.value.reportedAt)
                if (status.isAlarm) assertTrue(connected.executeLine("\$X").accepted)
                val rateFlow = connected.machineSettings[110]
                val settings = connected.executeLine("$$")
                assertTrue(settings.accepted)
                val rate = settings.responseLines.single { it.startsWith("$110=") }.substringAfter('=')
                assertEquals(rate, rateFlow.value.value)
                val enumeration = connected.executeLine("\$ES")
                assertTrue(enumeration.accepted)
                assertTrue(enumeration.responseLines.any { it.startsWith("[SETTING:110|") })
                val observed = rateFlow.value
                assertEquals(rate, observed.value)
                assertEquals("X-axis maximum rate", observed.name)
                assertEquals("mm/min", observed.metadata?.unit)
                assertEquals(SettingDataType.DECIMAL, observed.metadata?.dataType)
                val description = connected.executeLine("\$SED=110")
                assertTrue(description.accepted)
                assertTrue(description.responseLines.any { it.startsWith("[SETTINGDESCR:110|") })
                val help = assertNotNull(rateFlow.value.description)
                assertTrue(help.isNotBlank())
                assertEquals(observed.copy(description = help), rateFlow.value)
                val rejected = connected.executeLine("G999")
                assertFalse(rejected.accepted)
                assertEquals(20, rejected.errorCode)
                assertTrue(connected.executeLine("G90").accepted)
                assertEquals(Connection.CONNECTED, connected.state.value.connection)
                val modal = connected.executeLine("\$G")
                assertTrue(modal.accepted)
                assertTrue(modal.responseLines.any { it.startsWith("[GC:") })
                // Kill the actual peer and verify production EOF handling and observation health.
                simulator.close()
                connected.state.first { it.connection == Connection.FAILED }
                assertNull(rateFlow.value.value)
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

    @EnabledOnOs(OS.LINUX, disabledReason = "X-limit injection requires piped stdin. The Windows simulator reads console keys.")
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
                        session.state.first { it.status?.fields?.get("FW") == "grblHAL" && it.status?.executionState == "Tool" }
                        session.sendRealtime(RealtimeCommand.TOOL_ACK).getOrThrow()
                        assertEquals("Tool", session.queryStatus().executionState)
                        assertFalse(pending.isCompleted)
                        if (abort) {
                            session.stop().getOrThrow()
                            assertFailsWith<CommandCorrelationException> { pending.await() }
                        } else {
                            session.sendRealtime(RealtimeCommand.CYCLE_START).getOrThrow()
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

    private fun CoroutineScope.pollJogStatus(session: GrblMachineSession) = launch {
        while (isActive) {
            delay(JOG_STATUS_INTERVAL)
            session.sendRealtime(RealtimeCommand.STATUS_QUERY).getOrThrow()
        }
    }

    @Test fun `relative jog inherits the active linear units`() = runBlocking<Unit> {
        Simulator(directory).use { simulator ->
            val session = simulator.connect(this)
            try {
                withTimeout(15.seconds) {
                    if (session.queryStatus().isAlarm) assertTrue(session.executeLine("\$X").accepted)
                    assertTrue(session.executeLine("\$I+").accepted)
                    assertTrue(session.executeLine("\$13=0").accepted)
                    for ((mode, travel) in listOf("G21" to 0.5, "G20" to 12.7)) {
                        assertTrue(session.executeLine("$mode G90").accepted)
                        val start = assertNotNull(session.queryStatus().machinePosition[Axis.X])
                        assertTrue(session.jog(JogRequest(Axis.X, -0.5, 30.0)).accepted)
                        // Wait for completed travel, independently of any one realtime status request.
                        val poller = pollJogStatus(session)
                        val end = try {
                            session.state.first { snapshot ->
                                val status = snapshot.status ?: return@first false
                                val x = status.machinePosition[Axis.X] ?: return@first false
                                status.executionState == "Idle" && x != start
                            }
                        } finally {
                            poller.cancelAndJoin()
                        }
                        val status = assertNotNull(end.status)
                        assertEquals(start - travel, assertNotNull(status.machinePosition[Axis.X]), 0.01)
                        assertTrue(session.executeLine("\$G").responseLines.any { " $mode " in it })
                    }
                }
            } finally {
                session.close()
                withContext(NonCancellable) { session.awaitClosed() }
            }
        }
    }

    @Test fun `jog cancel observes Idle and preserves work coordinates and modal state on TCP`() = runBlocking<Unit> {
        Simulator(directory).use { simulator ->
            val session = simulator.connect(this)
            try {
                withTimeout(15.seconds) {
                    if (session.queryStatus().isAlarm) assertTrue(session.executeLine("\$X").accepted)
                    assertTrue(session.executeLine("\$I").accepted)
                    assertTrue(session.executeLine("G21 G90 G54").accepted)
                    assertTrue(session.executeLine("G10 L2 P1 X3").accepted)
                    val offset = session.executeLine("\$#").responseLines.single { it.startsWith("[G54:") }
                    val modal = session.executeLine("\$G").responseLines.single { it.startsWith("[GC:") }
                    assertEquals("Idle", session.queryStatus().executionState)
                    repeat(2) {
                        assertTrue(session.jog(JogRequest(Axis.X, 4.0, 30.0)).accepted)
                    }
                    withTimeout(2.seconds) {
                        while (session.queryStatus().executionState != "Jog") delay(SIMULATOR_POLL_INTERVAL)
                    }
                    // This session has no Controller to poll during deceleration.
                    val poller = pollJogStatus(session)
                    val cancelled = try {
                        assertIs<RealtimeOutcome.Success>(session.jogCancel())
                    } finally {
                        poller.cancelAndJoin()
                    }
                    assertEquals("Idle", cancelled.status?.executionState)
                    assertTrue(session.state.value.normalCommandsSynchronized)
                    assertTrue(offset in session.executeLine("\$#").responseLines)
                    assertTrue(modal in session.executeLine("\$G").responseLines)
                    assertEquals(1, session.recentCommunication.count {
                        it.direction == CommunicationEvent.Direction.TX && it.text == "0x85"
                    })
                    assertTrue(session.recentCommunication.none {
                        it.direction == CommunicationEvent.Direction.TX && it.text == "0x18"
                    })
                }
            } finally {
                session.close()
                withContext(NonCancellable) { session.awaitClosed() }
            }
        }
    }

    @Test fun `official simulator browses and reads PosixFs text programs`() = runBlocking<Unit> {
        val storage = Files.createDirectory(directory.resolve("storage"))
        Files.createDirectory(storage.resolve("jobs"))
        Files.writeString(storage.resolve("part.nc"), "G0 X1\nM30")

        Simulator(directory, storage).use { simulator ->
            withTimeout(20.seconds) {
                val session = simulator.connect(this)
                try {
                    assertTrue(session.executeLine("\$I+").accepted)
                    assertTrue(session.executeLine("\$CWD=/jobs").accepted)
                    val roots = GrblFileSystem(session).discoverRoots()
                    val root = roots.single { it.name == "/" }
                    val program = assertIs<File>(root.list().single())
                    assertEquals("part.nc", program.name)
                    assertEquals(9L, program.size)
                    assertTrue(program.permissions.read)
                    assertFalse(program.permissions.write)
                    assertEquals("G0 X1\r\nM30\r\n", program.load().decodeToString())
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
