package no.grblcommander.desktop.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.Dispatchers
import no.grblcommander.core.controller.Controller
import no.grblcommander.core.controller.ControllerAction
import no.grblcommander.machine.session.MachineSnapshot

/** One set of observable actions for all retained screens in a window. */
internal class ComposableController(actual: Controller) : Controller by actual {
    override val home = ObservableAction(actual.home)
    override val unlock = ObservableAction(actual.unlock)
    override val cycleStart = ObservableAction(actual.cycleStart)
    override val feedHold = ObservableAction(actual.feedHold)
    override val reset = ObservableAction(actual.reset)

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

    internal class ObservableAction<T>(private val actual: ControllerAction<T>) : ControllerAction<T> by actual {
        override var enabled by mutableStateOf(actual.enabled)
            private set

        fun refresh() {
            enabled = actual.enabled
        }
    }
}
