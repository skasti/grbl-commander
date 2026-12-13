package no.grblcommander.desktop.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import kotlinx.coroutines.Dispatchers
import no.grblcommander.core.controller.Controller
import no.grblcommander.desktop.ui.components.controls.DigitalReadout as ReadoutControl

@Composable
internal fun DigitalReadout(controller: Controller, modifier: Modifier = Modifier) {
    val snapshot by controller.state.collectAsState(context = Dispatchers.Main)
    // Recheck freshness and late firmware metadata even when status reports stop.
    rememberCurrentTime()
    val axes = controller.firmwareInfo.axes
    // A replacement session may already be ahead of the collected snapshot.
    val state = snapshot.digitalReadoutState(
        axes.takeIf { controller.state.value === snapshot }.orEmpty(),
        controller.statusIsFresh(),
    )
    ReadoutControl(state, modifier)
}
