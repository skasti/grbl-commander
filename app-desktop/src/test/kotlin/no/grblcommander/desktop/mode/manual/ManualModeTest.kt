package no.grblcommander.desktop.mode.manual

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.waitUntilExactlyOneExists
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import no.grblcommander.core.connection.ControllerEndpoint
import no.grblcommander.core.connection.noPostConnectActions
import no.grblcommander.desktop.mode.ControllerFixture
import no.grblcommander.desktop.mode.utils.connection.ConnectionSettingsFixture
import no.grblcommander.desktop.ui.CommanderApp
import no.grblcommander.desktop.ui.runAtScreenshotSizes

@OptIn(ExperimentalTestApi::class)
class ManualModeTest {
    @Test
    fun `Manual shows the live DRO and shared operator actions`() = runAtScreenshotSizes { screenshot ->
        ControllerFixture().use { fixture ->
            fixture.transport.statusReport = "<Idle|MPos:12,5,3|WCO:2,1,0|WCS:G55>"
            setContent { CommanderApp(fixture.owner, fixture.settings) { emptyList() } }

            onNodeWithText("Manual").performClick()
            onNodeWithTag("manual-workspace").assertIsDisplayed()
            onNode(hasText("DISCONNECTED") and hasAnyAncestor(hasTestTag("manual-dro"))).assertIsDisplayed()
            onNodeWithTag("softkey-F5").assertTextContains("Home")
            onNodeWithTag("softkey-F6").assertTextContains("Unlock")
            onNodeWithTag("softkey-F7").assertTextContains("Soft Reset", substring = true)
            onNodeWithText("No confirmed linear axes").assertIsDisplayed()
            onNodeWithText("Increment (mm)").assertIsDisplayed()
            onNodeWithTag("manual-increment-0.001").assertIsSelected()
            screenshot("manual-disconnected")

            fixture.connect()
            runBlocking { fixture.transport.emit("[AXS:3:XYZ]\n") }
            waitUntilExactlyOneExists(hasText("10.000"), timeoutMillis = 5_000)
            onNodeWithTag("manual-dro").assertIsDisplayed()
            onNodeWithTag("manual-axis-X").assertIsSelected()
            onNodeWithTag("manual-axis-A").assertDoesNotExist()
            fixture.transport.drainWrites()
            onNodeWithTag("manual-axis-Y").performClick().assertIsSelected()
            onNodeWithTag("manual-axis-X").assertIsNotSelected()
            onNodeWithTag("manual-increment-0.01").performClick().assertIsSelected()
            assertTrue(fixture.transport.drainWrites().all { it == "?" || it == "\u0087" })
            screenshot("manual-connected")

            onNodeWithText("Program").performClick()
            onNodeWithTag("manual-workspace").assertDoesNotExist()
            onNodeWithText("Manual").performClick()
            onNodeWithTag("manual-axis-Y").assertIsSelected()
            onNodeWithTag("manual-increment-0.01").assertIsSelected()
        }
    }

    @Test
    fun `A replacement session exposes only its own confirmed linear axes`() = runAtScreenshotSizes(capture = false) { _ ->
        ConnectionSettingsFixture().use { fixture ->
            val endpoint = ControllerEndpoint.Tcp("localhost", 4321, noPostConnectActions())
            setContent { CommanderApp(fixture.owner, fixture.settings) { emptyList() } }
            onNodeWithText("Manual").performClick()

            runBlocking {
                fixture.owner.connect(endpoint)
                fixture.transports.single().emit("[AXS:3:XYZ]\n")
            }
            waitUntilExactlyOneExists(hasTestTag("manual-axis-Z"), timeoutMillis = 5_000)
            onNodeWithTag("manual-axis-Z").performClick().assertIsSelected()

            runBlocking { fixture.owner.disconnect() }
            waitUntilExactlyOneExists(hasText("No confirmed linear axes"), timeoutMillis = 5_000)
            onNodeWithTag("manual-axis-Z").assertDoesNotExist()

            runBlocking {
                fixture.owner.connect(endpoint)
                fixture.transports.last().emit("[AXS:3:XYA]\n")
            }
            waitUntilExactlyOneExists(hasTestTag("manual-axis-X"), timeoutMillis = 5_000)
            onNodeWithTag("manual-axis-Z").assertDoesNotExist()
            onNodeWithTag("manual-axis-A").assertDoesNotExist()
            onNodeWithTag("manual-axis-X").assertIsSelected()
        }
    }
}
