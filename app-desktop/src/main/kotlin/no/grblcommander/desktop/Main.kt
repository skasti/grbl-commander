package no.grblcommander.desktop

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import java.awt.Dimension
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import no.grblcommander.core.connection.ControllerSettings
import no.grblcommander.core.controller.DefaultController
import no.grblcommander.core.filesystem.NativeRootSettings
import no.grblcommander.desktop.generated.resources.Res
import no.grblcommander.desktop.generated.resources.grbl_commander_icon
import no.grblcommander.desktop.ui.CommanderApp
import no.grblcommander.desktop.ui.ManualToolChangeHost
import no.grblcommander.desktop.ui.syntax.LocalSyntax
import no.grblcommander.desktop.ui.syntax.SyntaxDefinitions
import org.jetbrains.compose.resources.painterResource

fun main() {
    val syntax = SyntaxDefinitions.load()
    val applicationJob = SupervisorJob()
    val scope = CoroutineScope(applicationJob + Dispatchers.Default)
    val toolChanges = ManualToolChangeHost()
    val connection = DefaultController(scope, onToolChange = toolChanges::show)
    val roots = NativeRootSettings()
    val settings = DesktopConnectionSettings(connection, ControllerSettings(), scope)
    scope.launch {
        try {
            roots.createIfMissing()
        } catch (failure: IOException) {
            System.err.println("Could not create native root settings: ${failure.message}")
        }
    }
    try {
        // Let Compose return so finally can close and await the machine connection.
        application(exitProcessOnExit = false) {
            Window(
                onCloseRequest = ::exitApplication,
                title = "GRBL Commander",
                icon = painterResource(Res.drawable.grbl_commander_icon),
                state = rememberWindowState(width = 1680.dp, height = 1050.dp),
            ) {
                DisposableEffect(window) {
                    fun updateMinimumSize() {
                        val insets = window.insets
                        val minimumSize = Dimension(1024 + insets.left + insets.right, 720 + insets.top + insets.bottom)
                        if (window.minimumSize != minimumSize) window.minimumSize = minimumSize
                    }

                    // AWT sizes the outer frame. The window manager may report insets after showing it.
                    val listener = object : ComponentAdapter() {
                        override fun componentShown(event: ComponentEvent) = updateMinimumSize()
                        override fun componentResized(event: ComponentEvent) = updateMinimumSize()
                    }
                    window.addComponentListener(listener)
                    updateMinimumSize()
                    onDispose { window.removeComponentListener(listener) }
                }
                CompositionLocalProvider(LocalSyntax provides syntax) {
                    CommanderApp(connection, settings, toolChanges, roots::load)
                }
            }
        }
    } finally {
        runBlocking {
            settings.stopStartup()
            connection.close()
            applicationJob.cancelAndJoin()
        }
    }
}
