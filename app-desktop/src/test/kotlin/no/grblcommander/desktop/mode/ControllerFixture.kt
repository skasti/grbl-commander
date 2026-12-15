package no.grblcommander.desktop.mode

import no.grblcommander.core.controller.Controller
import no.grblcommander.desktop.DesktopConnectionSettings
import no.grblcommander.desktop.ui.ManualToolChangeHost
import java.util.UUID
import java.util.prefs.Preferences
import kotlinx.coroutines.*
import no.grblcommander.configuration.ControllerEndpointPreferences
import no.grblcommander.core.connection.*
import no.grblcommander.machine.session.GrblMachineSession

internal open class ControllerFixture : AutoCloseable {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val transport = ConnectionTestTransport()
    val toolChanges = ManualToolChangeHost()
    val owner = Controller(scope, { _, child -> GrblMachineSession(transport, child) }, onToolChange = toolChanges::show)
    private val node = Preferences.userRoot().node("no/grblcommander/tests/${UUID.randomUUID()}")
    val settings = DesktopConnectionSettings(owner, ControllerSettings(ControllerEndpointPreferences(node)), scope)
    fun connect() = runBlocking { owner.connect(ControllerEndpoint.Tcp("localhost", 4321, no.grblcommander.core.connection.noPostConnectActions())) }
    override fun close() {
        runBlocking { owner.close() }; scope.cancel()
        node.removeNode(); Preferences.userRoot().flush()
    }
}
