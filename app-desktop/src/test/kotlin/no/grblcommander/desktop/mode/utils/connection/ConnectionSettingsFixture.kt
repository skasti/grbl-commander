package no.grblcommander.desktop.mode.utils.connection

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import no.grblcommander.core.connection.ConnectionTestTransport
import no.grblcommander.core.connection.ControllerEndpointDraft
import no.grblcommander.core.connection.ControllerSettings
import no.grblcommander.core.connection.description
import no.grblcommander.core.controller.DefaultController
import no.grblcommander.desktop.DesktopConnectionSettings
import no.grblcommander.desktop.mode.TestConfigurationStorage
import no.grblcommander.desktop.mode.forTestWindow
import no.grblcommander.desktop.mode.utils.terminal.Terminal
import no.grblcommander.desktop.ui.layout.AppShell
import no.grblcommander.desktop.ui.layout.ShellState
import no.grblcommander.desktop.ui.navigation.BottomSoftKeySlot
import no.grblcommander.desktop.ui.navigation.ScreenStack
import no.grblcommander.desktop.ui.navigation.ScreenStackHost
import no.grblcommander.desktop.ui.navigation.SoftKeySlot
import no.grblcommander.desktop.ui.navigation.activateSoftKey
import no.grblcommander.desktop.ui.rememberCurrentTime
import no.grblcommander.machine.session.GrblMachineSession
import no.grblcommander.machine.session.MachineSession
import no.grblcommander.machine.session.MachineSnapshot.Connection

internal class ConnectionSettingsFixture : AutoCloseable {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val storage = TestConfigurationStorage()
    var autoStatus = true
    val transports = java.util.concurrent.CopyOnWriteArrayList<ConnectionTestTransport>()
    val awaitEntered = AtomicInteger()
    var releaseClose: CompletableDeferred<Unit>? = null
    val owner = DefaultController(scope, { _, child ->
        val transport = ConnectionTestTransport().apply { autoStatus = this@ConnectionSettingsFixture.autoStatus }
        transports += transport
        val session = GrblMachineSession(
            transport, child, handshakeTimeout = 30.seconds,
        )
        object : MachineSession by session {
            override suspend fun awaitClosed() {
                awaitEntered.incrementAndGet()
                releaseClose?.await()
                session.awaitClosed()
            }
        }
    })
    val settings = DesktopConnectionSettings(owner, ControllerSettings(storage), scope)
    val root = Terminal(owner.forTestWindow(scope), settings)
    val stack = ScreenStack(root)
    val draft = ControllerEndpointDraft(ControllerEndpointDraft.Transport.TCP, "localhost", "4321", postConnect = no.grblcommander.core.connection.noPostConnectActions())
    override fun close() {
        storage.releaseSave.countDown()
        releaseClose?.complete(Unit)
        runBlocking { withTimeout(5_000) { owner.close() } }
        scope.cancel()
    }
}

@OptIn(ExperimentalTestApi::class)
internal fun ComposeUiTest.openConnectionSettings(fixture: ConnectionSettingsFixture): ControllerConnectionSettings {
    setContent {
        MaterialTheme(colorScheme = darkColorScheme()) {
            val state by fixture.owner.state.collectAsState()
            val now = rememberCurrentTime()
            val status = state.connection.name +
                (if (state.connection == Connection.CONNECTED && !fixture.owner.statusIsFresh()) " · stale" else "") +
                (state.alarmCode?.let { " · ALARM:$it" } ?: state.status?.executionState?.let { " · $it" }.orEmpty())
            AppShell(ShellState("Connection settings", fixture.owner.selectedEndpoint.value?.description() ?: "No controller endpoint selected", status),
                { fixture.stack }) { ScreenStackHost(fixture.stack) }
        }
    }
    runOnIdle { fixture.root.openConnection() }
    waitUntil(timeoutMillis = 5_000) {
        fixture.stack.softKeyDefinition(BottomSoftKeySlot.F7)?.enabled() == true
    }
    return (fixture.stack.top as ControllerConnectionSettings).also { screen ->
        runOnIdle { screen.draft = fixture.draft }
    }
}

@OptIn(ExperimentalTestApi::class)
internal fun ComposeUiTest.activate(fixture: ConnectionSettingsFixture, slot: SoftKeySlot): Boolean {
    var activated = false
    runOnIdle { activated = activateSoftKey({ fixture.stack }, slot) }
    return activated
}
