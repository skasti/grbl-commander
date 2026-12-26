package no.grblcommander.desktop.ui.components.controls

import no.grblcommander.machine.firmware.ReportedAxis
import no.grblcommander.machine.protocol.WorkCoordinateSystem
import no.grblcommander.machine.session.MachineSnapshot
import no.grblcommander.machine.session.MachineSnapshot.Connection

internal data class DigitalReadoutState(
    val axes: List<ReadoutAxis>,
    val availability: ReadoutAvailability,
    val availableWorkCoordinateSystems: List<WorkCoordinateSystem> = emptyList(),
    val activeWorkCoordinateSystem: String? = null,
    val inchCoordinates: Boolean = false,
)

internal data class ReadoutAxis(val slot: ReportedAxis, val work: Double?, val machine: Double?) {
    val label get() = slot.label
}

internal enum class ReadoutAvailability {
    Live, Stale, Disconnected, Unavailable,
}

private val standardSystems = WorkCoordinateSystem.entries.takeWhile { it <= WorkCoordinateSystem.G59 }

internal fun MachineSnapshot.digitalReadoutState(
    axes: List<ReportedAxis>,
    fresh: Boolean,
    supportedWCOs: List<String>? = null,
): DigitalReadoutState {
    val observation = status.takeIf { connection == Connection.CONNECTED }
    val availability = when {
        connection == Connection.DISCONNECTED || connection == Connection.FAILED || connection == Connection.CLOSED ->
            ReadoutAvailability.Disconnected
        observation == null -> ReadoutAvailability.Unavailable
        !fresh -> ReadoutAvailability.Stale
        axes.isEmpty() -> ReadoutAvailability.Unavailable
        else -> ReadoutAvailability.Live
    }
    val active = parserState.activeWorkCoordinateSystem.takeIf { observation != null }
    val systems = WorkCoordinateSystem.entries.filter {
        it in standardSystems || it == active || supportedWCOs?.contains(it.code) == true
    }
    return DigitalReadoutState(
        axes = axes.map { slot ->
            if (observation == null) ReadoutAxis(slot, null, null)
            else ReadoutAxis(slot, observation.workPosition[slot], observation.machinePosition[slot])
        },
        availability = availability,
        availableWorkCoordinateSystems = systems,
        activeWorkCoordinateSystem = active?.code,
    )
}
