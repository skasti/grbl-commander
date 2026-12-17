package no.grblcommander.desktop.mode

import kotlinx.coroutines.*
import no.grblcommander.core.connection.*
import no.grblcommander.core.controller.Controller
import no.grblcommander.core.controller.DefaultController
import no.grblcommander.desktop.DesktopConnectionSettings
import no.grblcommander.desktop.ui.ComposableController
import no.grblcommander.desktop.ui.ManualToolChangeHost
import no.grblcommander.machine.session.GrblMachineSession

internal open class ControllerFixture : AutoCloseable {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val transport = ConnectionTestTransport()
    val toolChanges = ManualToolChangeHost()
    val owner = DefaultController(scope, { _, child -> GrblMachineSession(transport, child) }, onToolChange = toolChanges::show)
    val controller by lazy { owner.forTestWindow(scope) }
    val settings = DesktopConnectionSettings(owner, ControllerSettings(TestConfigurationStorage()), scope)
    fun connect() = runBlocking { owner.connect(ControllerEndpoint.Tcp("localhost", 4321, no.grblcommander.core.connection.noPostConnectActions())) }
    override fun close() {
        runBlocking { owner.close() }; scope.cancel()
    }
}

internal fun Controller.forTestWindow(scope: CoroutineScope) =
    ComposableController(this, scope) { _, failure -> throw failure }
