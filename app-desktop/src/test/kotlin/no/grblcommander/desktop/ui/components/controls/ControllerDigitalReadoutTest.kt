package no.grblcommander.desktop.ui.components.controls

import androidx.compose.ui.test.*
import kotlin.test.Test
import kotlinx.coroutines.runBlocking
import no.grblcommander.desktop.mode.ControllerFixture
import no.grblcommander.desktop.ui.runAtScreenshotSizes

@OptIn(ExperimentalTestApi::class)
class ControllerDigitalReadoutTest {
    @Test fun updatesWithoutAnObservingParent() = runAtScreenshotSizes(capture = false) {
        ControllerFixture().use { fixture ->
            setContent { DigitalReadout(fixture.controller) }
            onNodeWithText("DISCONNECTED").assertIsDisplayed()

            fixture.connect()
            fixture.transport.autoStatus = false
            runBlocking { fixture.transport.emit("<Idle|MPos:12,5,3|WCO:2,1,0|WCS:G55>\n") }
            waitUntilExactlyOneExists(hasText("Unavailable"), timeoutMillis = 5_000)
            runBlocking { fixture.transport.emit("[AXS:3:XYZ]\n") }
            waitUntilExactlyOneExists(hasText("10.000"), timeoutMillis = 5_000)
            onNodeWithText("G55").assertIsSelected()
            onNodeWithText("X").assertIsEnabled()
            onNodeWithText("G54").assertIsEnabled()
            waitUntilExactlyOneExists(hasText("STALE"), timeoutMillis = 6_000)
            onNodeWithText("10.000").assertIsDisplayed()
            onNodeWithText("X").assertIsNotEnabled()
            onNodeWithText("G54").assertIsNotEnabled()
        }
    }
}
