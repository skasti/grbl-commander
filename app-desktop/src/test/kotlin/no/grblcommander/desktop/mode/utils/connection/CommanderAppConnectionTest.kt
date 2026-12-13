package no.grblcommander.desktop.mode.utils.connection

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import no.grblcommander.configuration.ControllerEndpointPreferences
import no.grblcommander.core.connection.ControllerSettings
import no.grblcommander.core.controller.Controller
import no.grblcommander.desktop.DesktopConnectionSettings
import no.grblcommander.desktop.ui.CommanderApp
import no.grblcommander.desktop.ui.runAtScreenshotSizes
import no.grblcommander.machine.session.MachineSnapshot.Connection
import java.util.UUID
import java.util.prefs.Preferences
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class CommanderAppConnectionTest {
    @Test fun `Save supersedes delayed startup`() = runBlocking {
        ConnectionSettingsFixture().use { fixture ->
            val saved = fixture.draft.copy(tcpPort = "1234")
            fixture.settings.save(saved)
            fixture.settings.presentationReady().join()
            assertTrue(fixture.transports.isEmpty())
            assertEquals(saved, fixture.settings.load())
        }
    }

    @Test fun `Save lets an admitted startup handshake finish`() = runBlocking {
        ConnectionSettingsFixture().use { fixture ->
            val saved = fixture.draft.copy(tcpPort = "1234")
            ControllerSettings(ControllerEndpointPreferences(fixture.preferences)).save(saved)
            fixture.autoStatus = false
            val startup = fixture.settings.presentationReady()
            withTimeout(5_000) {
                fixture.owner.state.first { it.connection == Connection.CONNECTING }
            }
            fixture.settings.save(fixture.draft)
            val transport = fixture.transports.single()
            assertEquals(saved.endpoint(), fixture.owner.selectedEndpoint.value)
            assertTrue(!transport.closed)
            transport.emit("<Idle>\n")
            withTimeout(5_000) { startup.join() }
            assertEquals(Connection.CONNECTED, fixture.owner.state.value.connection)
            assertEquals(fixture.draft, fixture.settings.load())
        }
    }

    @Test fun `startup storage failure stays in settings and leaves machine disconnected`() = runComposeUiTest {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val node = Preferences.userRoot().node("no/grblcommander/tests/${UUID.randomUUID()}")
        node.removeNode()
        val owner = Controller(scope, { _, _ -> error("A storage failure must not open a session") })
        val settings = DesktopConnectionSettings(owner, ControllerSettings(ControllerEndpointPreferences(node)), scope)
        try {
            setContent { CommanderApp(owner, settings) }
            waitUntil(timeoutMillis = 5_000) { settings.startupError.value != null }
            onNodeWithText("DISCONNECTED").assertExists()
            val detail = checkNotNull(settings.startupError.value)
            onNodeWithText(detail).assertDoesNotExist()
            onNodeWithContentDescription("Util").performClick()
            onNodeWithTag("softkey-R7").performClick()
            onNodeWithText(detail).performScrollTo().assertIsDisplayed()
            assertNull(owner.sessionIdentity.value)
        } finally {
            runBlocking { settings.stopStartup(); owner.close() }
            scope.cancel()
        }
    }

    @Test fun `automatic failure changes header only and details remain available in settings`() = runComposeUiTest {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val node = Preferences.userRoot().node("no/grblcommander/tests/${UUID.randomUUID()}")
        val preferences = ControllerEndpointPreferences(node)
        preferences.save("version=1\ntransport=TCP\nhost=localhost\nport=1234")
        var attempts = 0
        val owner = Controller(scope, { _, _ -> attempts++; error("Startup endpoint unavailable") })
        val settings = DesktopConnectionSettings(owner, ControllerSettings(preferences), scope)
        try {
            setContent { CommanderApp(owner, settings) }
            waitUntil(timeoutMillis = 5_000) { owner.state.value.failure != null }
            onNodeWithText("FAILED").assertExists()
            onNodeWithText("Startup endpoint unavailable", substring = true).assertDoesNotExist()
            onNodeWithTag("terminal-prompt").assertDoesNotExist() // Program mode was not replaced.
            onNodeWithContentDescription("Util").performClick()
            onNodeWithTag("softkey-R7").performClick()
            waitUntil(timeoutMillis = 5_000) {
                runCatching { onNodeWithText("Startup endpoint unavailable", substring = true).assertExists() }.isSuccess
            }
            assertEquals(1, attempts)
            assertNotNull(owner.state.value.failure)
        } finally {
            runBlocking { settings.stopStartup(); owner.close() }; scope.cancel()
            node.removeNode()
        }
    }

    @Test fun `gear selects Util and invalid form stays on same stack across modes without opening transport`() = runAtScreenshotSizes { screenshot ->
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        var opened = 0
        val owner = Controller(scope, { _, _ -> opened++; error("Invalid form must not open transport") })
        try {
            val settings = DesktopConnectionSettings(owner, ControllerSettings(ControllerEndpointPreferences(ConnectionTestPreferences())), scope)
            setContent { CommanderApp(owner, settings) }
            onNodeWithContentDescription("GRBL Commander splash screen").assertIsDisplayed()
            onNodeWithTag("softkey-F1").assertTextContains("F1")
                .assertTextContains("Open editor").assertIsEnabled()
            val unassignedSlots = (2..8).map { "F$it" } + (1..7).map { "R$it" }
            for (slot in unassignedSlots) {
                onNodeWithTag("softkey-$slot").assertIsDisplayed().assertTextContains(slot).assertIsNotEnabled()
            }
            val viewport = onRoot().getUnclippedBoundsInRoot()
            val firstKey = onNodeWithTag("softkey-F1").getUnclippedBoundsInRoot()
            val lastRightKey = onNodeWithTag("softkey-R7").getUnclippedBoundsInRoot()
            assertEquals(8.dp, firstKey.left - viewport.left)
            assertEquals(8.dp, viewport.right - lastRightKey.right)
            assertEquals(8.dp, viewport.bottom - lastRightKey.bottom)
            assertEquals(firstKey.bottom, lastRightKey.bottom, "R7 aligns with the bottom softkeys")
            screenshot("welcome")
            onNodeWithContentDescription("Util").performClick().assertIsSelected()
            onNodeWithText("R1").assertDoesNotExist()
            onNodeWithTag("softkey-R7").performClick()
            waitUntil(timeoutMillis = 5_000) {
                runCatching { onNodeWithTag("softkey-F7").assertIsEnabled() }.isSuccess
            }
            onNodeWithTag("softkey-F1").performClick()
            onNodeWithTag("softkey-F2").performClick()
            onNodeWithTag("connection-field-input").performTextReplacement("controller.example")
            onNodeWithTag("softkey-F7").performClick()
            onNodeWithTag("softkey-F3").performClick()
            onNodeWithTag("connection-field-input").performTextReplacement("0")
            onNodeWithTag("softkey-F7").performClick()
            onNodeWithText("0").assertExists()
            onRoot().performKeyInput { pressKey(Key.F6) }
            onNodeWithText("TCP port must be a number between 1 and 65535").assertExists()
            runOnIdle { assertEquals(0, opened); assertNull(owner.selectedEndpoint.value) }
            onNodeWithText("Program", substring = true).performClick()
            onNodeWithContentDescription("Util").performClick()
            onNodeWithText("controller.example").assertExists()
            onRoot().performKeyInput { keyDown(Key.ShiftLeft); pressKey(Key.F7); keyUp(Key.ShiftLeft) }
            onNodeWithTag("terminal-prompt").assertExists()
            onNodeWithText("Hostname / IP address").assertDoesNotExist()
            runOnIdle { assertEquals(0, opened) }
        } finally { runBlocking { owner.close() }; scope.cancel() }
    }
}
