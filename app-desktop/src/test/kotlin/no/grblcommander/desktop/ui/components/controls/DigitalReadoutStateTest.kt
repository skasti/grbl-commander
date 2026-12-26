package no.grblcommander.desktop.ui.components.controls

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import no.grblcommander.machine.firmware.ReportedAxis
import no.grblcommander.machine.protocol.ControllerStatus
import no.grblcommander.machine.protocol.Coordinates
import no.grblcommander.machine.protocol.GCodeParserState
import no.grblcommander.machine.protocol.WorkCoordinateSystem
import no.grblcommander.machine.session.MachineSnapshot
import no.grblcommander.machine.session.MachineSnapshot.Connection

class DigitalReadoutStateTest {
    private val labels = listOf("Z", "X", "A")
    private val axes = labels.mapIndexed(::ReportedAxis)
    private val status = ControllerStatus(
        executionState = "Idle",
        machinePosition = Coordinates(listOf(12.0, 4.0), labels),
        workPosition = Coordinates(listOf(-3.0), labels),
        fields = emptyMap(),
    )
    private val connected = MachineSnapshot(
        Connection.CONNECTED, status, parserState = GCodeParserState(activeWorkCoordinateSystem = WorkCoordinateSystem.G55),
    )

    @Test fun mapsIndependentReadingsInFirmwareOrder() {
        val live = connected.digitalReadoutState(axes, fresh = true)
        assertEquals(ReadoutAvailability.Live, live.availability)
        assertEquals(
            listOf(ReadoutAxis(axes[0], -3.0, 12.0), ReadoutAxis(axes[1], null, 4.0), ReadoutAxis(axes[2], null, null)),
            live.axes,
        )
        assertEquals(listOf("G54", "G55", "G56", "G57", "G58", "G59"), live.availableWorkCoordinateSystems.map { it.code })
        assertEquals("G55", live.activeWorkCoordinateSystem)
        assertFalse(live.inchCoordinates)
        val stale = connected.digitalReadoutState(axes, fresh = false)
        assertEquals(live.copy(availability = ReadoutAvailability.Stale), stale)
    }

    @Test fun changedLabelsDoNotRedirectStoredReadings() {
        val reordered = listOf("X", "Z", "A").mapIndexed(::ReportedAxis)
        val state = connected.digitalReadoutState(reordered, fresh = true)
        assertTrue(state.axes.all { it.machine == null && it.work == null })
    }

    @Test fun requiresConfirmedAxesAndWorkSystem() {
        val unknown = connected.digitalReadoutState(emptyList(), fresh = true)
        assertTrue(unknown.axes.isEmpty())
        assertEquals(ReadoutAvailability.Unavailable, unknown.availability)
        val missing = connected.copy(parserState = GCodeParserState())
        assertNull(missing.digitalReadoutState(axes, fresh = true).activeWorkCoordinateSystem)
        val extended = connected.copy(parserState = GCodeParserState(activeWorkCoordinateSystem = WorkCoordinateSystem.G59_2))
        val live = extended.digitalReadoutState(axes, fresh = true)
        assertEquals("G59.2", live.activeWorkCoordinateSystem)
        assertTrue(WorkCoordinateSystem.G59_2 in live.availableWorkCoordinateSystems)
    }

    @Test fun hidesRetainedReportsOutsideTheConnection() {
        for (connection in listOf(Connection.DISCONNECTED, Connection.FAILED, Connection.CLOSED, Connection.CONNECTING)) {
            val state = connected.copy(connection = connection).digitalReadoutState(axes, fresh = false)
            val expected = if (connection == Connection.CONNECTING) ReadoutAvailability.Unavailable
                else ReadoutAvailability.Disconnected
            assertEquals(expected, state.availability)
            assertNull(state.activeWorkCoordinateSystem)
            assertTrue(state.axes.all { it.machine == null && it.work == null })
        }
        val waiting = connected.copy(status = null).digitalReadoutState(axes, fresh = false)
        assertEquals(ReadoutAvailability.Unavailable, waiting.availability)
        assertNull(waiting.activeWorkCoordinateSystem)
    }
}
