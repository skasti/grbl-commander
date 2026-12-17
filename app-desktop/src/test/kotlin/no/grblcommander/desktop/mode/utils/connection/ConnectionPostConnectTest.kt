package no.grblcommander.desktop.mode.utils.connection

import androidx.compose.ui.test.*
import kotlinx.coroutines.runBlocking
import no.grblcommander.core.connection.PostConnectActions
import no.grblcommander.desktop.ui.navigation.BottomSoftKeySlot
import no.grblcommander.desktop.ui.runAtScreenshotSizes
import no.grblcommander.machine.session.MachineSnapshot.Connection
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class ConnectionPostConnectTest {
    @Test fun postConnectProgressAndOutcomeCaptures() = runAtScreenshotSizes { screenshot ->
        ConnectionSettingsFixture().use { fixture ->
            val screen = openConnectionSettings(fixture)
            runOnIdle { screen.draft = fixture.draft.copy(postConnect = PostConnectActions()) }
            onNodeWithTag("softkey-F6").performClick()
            waitUntil(timeoutMillis = 5_000) { fixture.owner.activeOperation.value != null && fixture.stack.softKeyDefinition(BottomSoftKeySlot.F7)!!.enabled() }
            onNodeWithText("Running post-connect actions…").assertExists()
            screenshot("connection-post-connect-pending")
            val transport = fixture.transports.single()
            runBlocking { assertEquals("\$I\n", transport.nextNonStatusWrite()) }
            transport.onWrite = { if (it.endsWith('\n')) transport.emit("ok\r\n") }
            runBlocking { transport.emit("error:3\r\n") }
            waitUntil(timeoutMillis = 5_000) { fixture.owner.activeOperation.value == null }
            onNodeWithTag("softkey-F6").performClick()
            onNodeWithTag("softkey-F1").performClick()
            waitUntil(timeoutMillis = 5_000) { fixture.owner.state.value.connection == Connection.DISCONNECTED && fixture.stack.softKeyDefinition(BottomSoftKeySlot.F7)!!.enabled() }
            onNodeWithTag("softkey-F6").performClick()
            waitUntil(timeoutMillis = 5_000) { fixture.transports.size == 2 && fixture.owner.activeOperation.value != null && fixture.stack.softKeyDefinition(BottomSoftKeySlot.F7)!!.enabled() }
            runBlocking {
                assertEquals("\$I\n", fixture.transports.last().nextNonStatusWrite())
                fixture.transports.last().emit("ALARM:1\r\n")
            }
            waitUntil(timeoutMillis = 5_000) { fixture.owner.activeOperation.value == null }
            screenshot("connection-post-connect-unsynchronized")
            runOnIdle { assertEquals(Connection.CONNECTED, fixture.owner.state.value.connection); assertTrue(fixture.owner.state.value.resetRequired) }
        }
    }
}
