package no.grblcommander.desktop.mode.manual

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.waitUntilExactlyOneExists
import kotlin.test.Test
import kotlinx.coroutines.runBlocking
import no.grblcommander.desktop.mode.ControllerFixture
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
            screenshot("manual-disconnected")

            fixture.connect()
            runBlocking { fixture.transport.emit("[AXS:3:XYZ]\n") }
            waitUntilExactlyOneExists(hasText("10.000"), timeoutMillis = 5_000)
            onNodeWithTag("manual-dro").assertIsDisplayed()
            screenshot("manual-connected")

            onNodeWithText("Program").performClick()
            onNodeWithTag("manual-workspace").assertDoesNotExist()
            onNodeWithText("Manual").performClick()
            onNodeWithTag("manual-workspace").assertIsDisplayed()
        }
    }
}
