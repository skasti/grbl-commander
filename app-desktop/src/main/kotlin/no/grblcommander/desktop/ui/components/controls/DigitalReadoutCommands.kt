package no.grblcommander.desktop.ui.components.controls

import java.math.BigDecimal
import java.math.MathContext
import kotlinx.coroutines.CancellationException
import no.grblcommander.core.commands.CommandOutcomeUnknownException
import no.grblcommander.core.controller.Controller
import no.grblcommander.core.controller.ControllerActionException
import no.grblcommander.core.controller.ControllerActionException.Reason
import no.grblcommander.desktop.ui.ComposableController
import no.grblcommander.machine.protocol.ControllerStateType
import no.grblcommander.machine.protocol.GCodeParserState.Units
import no.grblcommander.machine.protocol.WorkCoordinateSystem
import no.grblcommander.machine.session.MachineSnapshot

// AXS accepts arbitrary capital letters. Never interpolate another G-code word as an axis.
internal fun String.isCoordinateWord() = length == 1 && first() in "XYZABCUVW"

private val mmPerInch = BigDecimal("25.4")
private val coordinatePrecision = MathContext(9)

internal fun MachineSnapshot.canZeroAxis() =
    connection == MachineSnapshot.Connection.CONNECTED && normalCommandsSynchronized &&
        !resetInProgress && !resetRequired && alarmCode == null &&
        inState(ControllerStateType.IDLE, ControllerStateType.TOOL)

internal fun zeroWorkAxis(
    controller: ComposableController, axis: String, system: WorkCoordinateSystem, session: Controller.SessionIdentity,
) {
    setCoordinate(controller, "Zero $axis", axis, system, session, BigDecimal.ZERO)
}

internal fun editWorkCoordinate(
    controller: ComposableController,
    axis: String, system: WorkCoordinateSystem, session: Controller.SessionIdentity,
    epoch: Long, initial: Double, value: BigDecimal, index: Int,
) {
    setCoordinate(controller, "Set $axis", axis, system, session, value, index) { snapshot ->
        snapshot.commandEpoch == epoch &&
            snapshot.status?.workPosition?.getOrNull(index) == initial
    }
}

private fun setCoordinate(
    controller: ComposableController,
    name: String, axis: String, system: WorkCoordinateSystem, session: Controller.SessionIdentity,
    value: BigDecimal, index: Int = controller.firmwareInfo.axes.indexOf(axis),
    unchanged: (MachineSnapshot) -> Boolean = { true },
) {
    require(axis.isCoordinateWord())
    controller.request(name) {
        fun ready(snapshot: MachineSnapshot) =
            controller.sessionIdentity.value == session && snapshot.parserState.activeWorkCoordinateSystem == system &&
                snapshot.canZeroAxis() && index >= 0 && controller.firmwareInfo.axes.getOrNull(index) == axis &&
                snapshot.status?.workPosition?.getOrNull(index)?.isFinite() == true && unchanged(snapshot)

        try {
            // Zero is independent of both report and program units.
            val units = if (value.signum() == 0) null else coordinateUnits(controller, ::ready)
            val rotary = units != null && units.first != units.second && index >= 3 &&
                isRotaryAxis(controller, index, ::ready)
            val target = when {
                units == null || units.first == units.second || rotary -> value
                units.first == Units.INCHES -> value.multiply(mmPerInch, coordinatePrecision)
                else -> value.divide(mmPerInch, coordinatePrecision)
            }.stripTrailingZeros().toPlainString()
            // G10 numbers G54 through G59.3 as P1 through P9.
            val reply = controller.executeLine("G10 L20 P${system.ordinal + 1} $axis$target") { snapshot ->
                ready(snapshot) && (units == null || snapshot.parserState.units == units.second)
            }
            if (!reply.accepted) throw ControllerActionException(Reason.REJECTED, "error:${reply.errorCode}")
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: ControllerActionException) {
            throw failure
        } catch (failure: Exception) {
            val reason = if (failure is CommandOutcomeUnknownException) Reason.UNCONFIRMED else Reason.NOT_SENT
            throw ControllerActionException(reason, failure.message ?: "$name failed", failure)
        }
    }
}

// grblHAL setting 376 numbers rotary flags from the fourth reported axis.
private suspend fun isRotaryAxis(controller: Controller, index: Int, ready: (MachineSnapshot) -> Boolean): Boolean {
    val setting = controller.executeLine("\$376", ready)
    val mask = setting.responseLines.singleOrNull { it.startsWith("\$376=") }
        ?.substringAfter('=')?.toUIntOrNull()
    check(setting.accepted && mask != null) { "Cannot verify rotary axis settings" }
    return mask and (1u shl (index - 3)) != 0u
}

private suspend fun coordinateUnits(controller: Controller, ready: (MachineSnapshot) -> Boolean): Pair<Units, Units> {
    val setting = controller.executeLine("\$13", ready)
    check(setting.accepted) { "Cannot read DRO units (error:${setting.errorCode})" }
    val report = when (setting.responseLines.singleOrNull { it.startsWith("\$13=") }) {
        "\$13=0" -> Units.MILLIMETERS
        "\$13=1" -> Units.INCHES
        else -> error("Cannot verify DRO units")
    }
    val modal = controller.executeLine("\$G", ready)
    val program = controller.state.value.parserState.units ?: error("Unknown program units")
    val word = if (program == Units.INCHES) "G20" else "G21"
    check(modal.accepted && modal.responseLines.any {
        it.startsWith("[GC:") && word in it.removePrefix("[GC:").removeSuffix("]").split(' ')
    }) { "Cannot verify program units" }
    return report to program
}
