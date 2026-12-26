package no.grblcommander.machine.session

import no.grblcommander.machine.protocol.ControllerStatus
import no.grblcommander.machine.protocol.Coordinates

internal fun ControllerStatus.withLabels(axes: List<String>) = copy(
    machinePosition = machinePosition.withLabels(axes),
    workPosition = workPosition.withLabels(axes),
    workCoordinateOffset = workCoordinateOffset.withLabels(axes),
)

internal fun ControllerStatus.resolveCoordinates(previous: ControllerStatus?, wcsChanged: Boolean): ControllerStatus {
    val diameter = if ("D" in fields) diameterMode else previous?.diameterMode
    val contextChanged = wcsChanged ||
        ("D" in fields && (diameter == null || diameter != previous?.diameterMode))
    val retained = if ("WCO" in fields || contextChanged) null else previous?.workCoordinateOffset
    val offset = if (workCoordinateOffset.isEmpty()) retained ?: Coordinates() else workCoordinateOffset
    fun compatible(position: Coordinates) = position.isEmpty() ||
        (position.size == offset.size && position.labels == offset.labels)

    val effective = if (compatible(machinePosition) && compatible(workPosition)) offset else Coordinates()

    fun derive(position: Coordinates, operation: (Double, Double) -> Double): Coordinates {
        if (position.isEmpty() || effective.isEmpty()) return Coordinates()
        val result = position.values.zip(effective.values, operation)
        return if (result.all { it.isFinite() }) Coordinates(result, position.labels) else Coordinates()
    }

    return copy(
        machinePosition = if (machinePosition.isEmpty()) derive(workPosition, Double::plus) else machinePosition,
        workPosition = if (workPosition.isEmpty()) derive(machinePosition, Double::minus) else workPosition,
        workCoordinateOffset = effective,
        diameterMode = diameter,
    )
}

/** A modal report has no simultaneous WCO. Keep only positions supplied on the wire. */
internal fun ControllerStatus.withoutWorkCoordinateOffset(): ControllerStatus =
    copy(
        workCoordinateOffset = Coordinates(),
        machinePosition = if ("MPos" in fields) machinePosition else Coordinates(),
        workPosition = if ("WPos" in fields) workPosition else Coordinates(),
    )
