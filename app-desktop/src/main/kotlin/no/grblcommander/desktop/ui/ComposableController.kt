package no.grblcommander.desktop.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import no.grblcommander.core.commands.CommandOutcomeUnknownException
import no.grblcommander.core.controller.Controller
import no.grblcommander.core.controller.ControllerAction
import no.grblcommander.core.controller.ControllerActionException
import no.grblcommander.core.controller.ControllerActionException.Reason
import no.grblcommander.desktop.ui.navigation.SoftKeyDefinition
import no.grblcommander.machine.protocol.ControllerStateType
import no.grblcommander.machine.protocol.WorkCoordinateSystem
import no.grblcommander.machine.session.MachineSnapshot

/** One set of observable actions for all retained screens in a window. */
internal class ComposableController(
    actual: Controller,
    private val windowScope: CoroutineScope,
    private val reportFailure: (String, ControllerActionException) -> Unit,
) : Controller by actual {
    override val home = ObservableAction("Home", actual.home)
    override val unlock = ObservableAction("Unlock", actual.unlock)
    override val cycleStart = ObservableAction("Cycle Start", actual.cycleStart)
    override val feedHold = ObservableAction("Feed Hold", actual.feedHold)
    override val reset = ObservableAction("Soft Reset", actual.reset)

    /** Observe once at the window root, including operation changes and expiry without a report. */
    @Composable
    fun observeState(): MachineSnapshot {
        val snapshot = state.collectAsState(context = Dispatchers.Main).value
        activeOperation.collectAsState(context = Dispatchers.Main).value
        rememberCurrentTime()
        SideEffect {
            refreshAvailability()
        }
        return snapshot
    }

    private fun refreshAvailability() {
        home.refresh()
        unlock.refresh()
        cycleStart.refresh()
        feedHold.refresh()
        reset.refresh()
    }

    fun requestWCS(system: WorkCoordinateSystem, session: Controller.SessionIdentity) {
        request("Select ${system.code}") {
            if (sessionIdentity.value == session && state.value.parserState.activeWorkCoordinateSystem != system) {
                changeWCS(system)
            }
        }
    }

    fun requestZero(axis: String, system: WorkCoordinateSystem, session: Controller.SessionIdentity) {
        require(axis in setOf("X", "Y", "Z"))
        request("Zero $axis") {
            // G10 numbers G54 through G59.3 as P1 through P9.
            val reply = try {
                executeLine("G10 L20 P${system.ordinal + 1} ${axis}0") { snapshot ->
                    sessionIdentity.value == session && snapshot.parserState.activeWorkCoordinateSystem == system &&
                        snapshot.canZeroAxis() && axis in firmwareInfo.axes
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                val reason = if (failure is CommandOutcomeUnknownException) Reason.UNCONFIRMED else Reason.NOT_SENT
                throw ControllerActionException(reason, failure.message ?: "Zero $axis failed", failure)
            }
            if (!reply.accepted) throw ControllerActionException(Reason.REJECTED, "error:${reply.errorCode}")
        }
    }

    private fun request(name: String, action: suspend () -> Unit) {
        // The Skiko composition dispatcher can resume inline on a controller thread.
        windowScope.launch(Dispatchers.Main) {
            try {
                action()
            } catch (failure: ControllerActionException) {
                reportFailure(name, failure)
            }
        }
    }

    internal inner class ObservableAction(
        private val name: String,
        private val actual: ControllerAction,
    ) : ControllerAction by actual {
        override var enabled by mutableStateOf(actual.enabled)
            private set

        fun refresh() {
            enabled = actual.enabled
        }

        fun softKey(label: String = name) = SoftKeyDefinition(
            label,
            action = ::request,
            enabled = { enabled },
            repeatable = false,
        )

        fun request() = request(name) { actual() }
    }
}

internal fun MachineSnapshot.canZeroAxis() =
    connection == MachineSnapshot.Connection.CONNECTED && normalCommandsSynchronized &&
        !resetInProgress && !resetRequired && alarmCode == null &&
        inState(ControllerStateType.IDLE, ControllerStateType.TOOL)
