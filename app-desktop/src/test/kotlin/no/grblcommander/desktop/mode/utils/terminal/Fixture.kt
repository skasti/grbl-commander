package no.grblcommander.desktop.mode.utils.terminal

import no.grblcommander.desktop.mode.ControllerFixture
import no.grblcommander.desktop.ui.ComposableController
import no.grblcommander.desktop.ui.navigation.ScreenStack

internal class Fixture : ControllerFixture() {
    val controller = ComposableController(owner)
    val terminal = Terminal(controller, settings)
    val util = ScreenStack(terminal)
}
