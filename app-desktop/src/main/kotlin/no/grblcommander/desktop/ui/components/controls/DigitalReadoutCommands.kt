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
    epoch: Long, initial: Double, value: BigDecimal,
) {
    setCoordinate(controller, "Set $axis", axis, system, session, value) { snapshot ->
        snapshot.commandEpoch == epoch &&
            snapshot.status?.workPosition?.getOrNull(controller.firmwareInfo.axes.indexOf(axis)) == initial
    }
}

private fun setCoordinate(
    controller: ComposableController,
    name: String, axis: String, system: WorkCoordinateSystem, session: Controller.SessionIdentity,
    value: BigDecimal, unchanged: (MachineSnapshot) -> Boolean = { true },
) {
    require(axis in setOf("X", "Y", "Z"))
    controller.request(name) {
        fun ready(snapshot: MachineSnapshot) =
            controller.sessionIdentity.value == session && snapshot.parserState.activeWorkCoordinateSystem == system &&
                snapshot.canZeroAxis() && axis in controller.firmwareInfo.axes && unchanged(snapshot)

        try {
            // Zero is independent of both report and program units.
            val units = if (value.signum() == 0) null else coordinateUnits(controller, ::ready)
            val target = when (units) {
                Units.INCHES to Units.MILLIMETERS -> value.multiply(mmPerInch, coordinatePrecision)
                Units.MILLIMETERS to Units.INCHES -> value.divide(mmPerInch, coordinatePrecision)
                else -> value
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
