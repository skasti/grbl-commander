package no.grblcommander.desktop.mode.utils.connection

import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.*
import kotlin.test.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import no.grblcommander.core.connection.ControllerSettings
import no.grblcommander.core.controller.DefaultController
import no.grblcommander.desktop.DesktopConnectionSettings
import no.grblcommander.desktop.mode.TestConfigurationStorage
import no.grblcommander.desktop.mode.forTestWindow
import no.grblcommander.desktop.mode.utils.terminal.Terminal
import no.grblcommander.desktop.ui.navigation.*

@OptIn(ExperimentalTestApi::class)
class UtilModeTest {
    @Test fun `connection stays on persistent Util stack and bank selection restores on return`() = runComposeUiTest {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val owner = DefaultController(scope)
        try {
            val root = Terminal(owner.forTestWindow(scope), DesktopConnectionSettings(owner, ControllerSettings(TestConfigurationStorage()), scope))
            val util = ScreenStack(root)
            val program = ScreenStack(object : Screen<Unit>(Unit) {
                @Composable override fun Content() { Text("Other mode") }
            })
            var active by mutableStateOf(util)
            setContent { ScreenStackHost(listOf(util, program), active) }
            onNodeWithTag("terminal-prompt").assertExists()
            runOnIdle {
                assertNull(util.softKeyDefinition(BottomSoftKeySlot.F6))
                assertEquals("Filters", util.softKeyDefinition(BottomSoftKeySlot.F7)!!.label)
                activateSoftKey({ util }, RightSoftKeySlot.R8)
                assertIs<ControllerConnectionSettings>(util.top)
                assertNotNull(util.softKeyDefinition(BottomSoftKeySlot.F6))
                assertEquals("Post-Connect Actions", util.softKeyDefinition(BottomSoftKeySlot.F5)!!.label)
                assertEquals("Save", util.softKeyDefinition(BottomSoftKeySlot.F7)!!.label)
                assertEquals(setOf(RightSoftKeySlot.R8), util.effectiveRightKeys.keys)
                assertEquals("⌨\nTerminal", util.softKeyDefinition(RightSoftKeySlot.R8)!!.label)
                assertEquals(2, util.size)
            }
            waitUntil(timeoutMillis = 5_000) {
                runCatching { onNodeWithText("Serial / USB").assertExists() }.isSuccess
            }
            runOnIdle {
                (util.top as ControllerConnectionSettings).draft =
                    (util.top as ControllerConnectionSettings).draft.copy(host = "unsaved.example")
                active = program
            }
            onNodeWithText("Other mode").assertExists()
            runOnIdle {
                active = util
                assertEquals("unsaved.example", (util.top as ControllerConnectionSettings).draft.host)
            }
            onNodeWithText("Controller connection").assertExists()
            runOnIdle {
                activateSoftKey({ util }, RightSoftKeySlot.R8)
                assertSame(root, util.top)
                assertNull(util.softKeyDefinition(BottomSoftKeySlot.F6))
                assertEquals("Filters", util.softKeyDefinition(BottomSoftKeySlot.F7)!!.label)
                assertNull(util.softKeyDefinition(BottomSoftKeySlot.F5))
                assertNull(owner.selectedEndpoint.value)
            }
        } finally {
            runBlocking { owner.close() }; scope.cancel()
        }
    }
}
