package no.grblcommander.desktop.ui

import androidx.compose.runtime.staticCompositionLocalOf
import no.grblcommander.core.controller.Controller

/** All retained modes share the application-owned command and observation boundary. */
val LocalController = staticCompositionLocalOf<Controller> {
    error("Application controller connection was not provided")
}
