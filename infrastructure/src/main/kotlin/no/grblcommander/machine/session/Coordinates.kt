package no.grblcommander.machine.session

import no.grblcommander.machine.protocol.ControllerStatus
import no.grblcommander.machine.protocol.WorkCoordinateSystem
import java.util.Collections

internal fun ControllerStatus.resolveCoordinates(previous: ControllerStatus?, previousWcs: WorkCoordinateSystem?): ControllerStatus {
    val wcs = if ("WCS" in fields) activeWorkCoordinateSystem else previousWcs
    val diameter = if ("D" in fields) diameterMode else previous?.diameterMode
    val contextChanged = ("WCS" in fields && (wcs == null || wcs != previousWcs)) ||
        ("D" in fields && (diameter == null || diameter != previous?.diameterMode))
    val retained = if ("WCO" in fields || contextChanged) null else previous?.workCoordinateOffset
    val offset = (workCoordinateOffset ?: retained)?.takeIf {
        (machinePosition == null || machinePosition.size == it.size) &&
            (workPosition == null || workPosition.size == it.size)
    }

    fun derive(position: List<Double>?, operation: (Double, Double) -> Double): List<Double>? {
        if (position == null || offset == null) return null
        val result = position.zip(offset, operation)
        return if (result.all { it.isFinite() }) Collections.unmodifiableList(result) else null
    }

    return copy(
        machinePosition = machinePosition ?: derive(workPosition, Double::plus),
        workPosition = workPosition ?: derive(machinePosition, Double::minus),
        workCoordinateOffset = offset,
        activeWorkCoordinateSystem = wcs,
        diameterMode = diameter,
    )
}

/** A modal report has no simultaneous WCO. Keep only positions supplied on the wire. */
internal fun ControllerStatus.withWorkCoordinateSystem(wcs: WorkCoordinateSystem?): ControllerStatus =
    if (wcs == activeWorkCoordinateSystem) this else copy(
        activeWorkCoordinateSystem = wcs,
        workCoordinateOffset = null,
        machinePosition = machinePosition.takeIf { "MPos" in fields },
        workPosition = workPosition.takeIf { "WPos" in fields },
    )
