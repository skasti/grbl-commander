package no.grblcommander.desktop.mode.manual

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.waitUntilExactlyOneExists
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import no.grblcommander.core.connection.ControllerEndpoint
import no.grblcommander.core.connection.noPostConnectActions
import no.grblcommander.desktop.mode.ControllerFixture
import no.grblcommander.desktop.mode.utils.connection.ConnectionSettingsFixture
import no.grblcommander.desktop.ui.CommanderApp
import no.grblcommander.desktop.ui.layout.AppShell
import no.grblcommander.desktop.ui.layout.ShellState
import no.grblcommander.desktop.ui.navigation.ScreenStack
import no.grblcommander.desktop.ui.navigation.ScreenStackHost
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
            onNodeWithTag("manual-mpg").assertIsDisplayed().assertIsNotEnabled()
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
            val wheel = onNodeWithTag("manual-mpg").assertIsDisplayed().assertIsEnabled()
            screenshot("manual-connected")
            wheel.performTouchInput {
                down(center + Offset(60f, 0f))
                moveTo(center + Offset(60f, 48f))
            }
            onNodeWithTag("manual-axis-Y").assertIsNotEnabled()
            onNodeWithTag("manual-increment-0.01").assertIsNotEnabled()
            screenshot("manual-mpg-active")
            wheel.performTouchInput { up() }
            assertTrue(fixture.transport.drainWrites().all { it == "?" || it == "\u0087" })

            onNodeWithText("Program").performClick()
            onNodeWithTag("manual-workspace").assertDoesNotExist()
            onNodeWithText("Manual").performClick()
            onNodeWithTag("manual-axis-Y").assertIsSelected()
            onNodeWithTag("manual-increment-0.01").assertIsSelected()
        }
    }

    @Test
    fun `Manual freezes axis and increment during a wheel gesture without requesting motion`() = runAtScreenshotSizes(capture = false) { _ ->
        ControllerFixture().use { fixture ->
            val samples = mutableListOf<Triple<String, Double, Int>>()
            val stack = ScreenStack(ManualMode(fixture.controller) { axis, incrementMm, ticks ->
                samples += Triple(axis, incrementMm, ticks)
            })
            setContent {
                fixture.controller.observeState()
                AppShell(ShellState.startup(), { stack }) { ScreenStackHost(stack) }
            }
            fixture.connect()
            runBlocking { fixture.transport.emit("[AXS:3:XYZ]\n") }
            waitUntilExactlyOneExists(hasTestTag("manual-axis-X"), timeoutMillis = 5_000)
            fixture.transport.drainWrites()
            val wheel = onNodeWithTag("manual-mpg")
            val y = onNodeWithTag("manual-axis-Y")
            val step = onNodeWithTag("manual-increment-0.01")
            val origin = wheel.fetchSemanticsNode().boundsInRoot.topLeft
            val yPosition = y.fetchSemanticsNode().boundsInRoot.center - origin
            val stepPosition = step.fetchSemanticsNode().boundsInRoot.center - origin

            wheel.performTouchInput { down(0, center + Offset(60f, 0f)) }
            y.assertIsNotEnabled()
            step.assertIsNotEnabled()
            wheel.performTouchInput {
                down(1, yPosition)
                up(1)
                down(2, stepPosition)
                up(2)
                moveTo(0, center + Offset(60f, 48f))
                up(0)
            }
            runOnIdle {
                assertTrue(samples.sumOf { it.third } > 0)
                assertTrue(samples.all { it.first == "X" && it.second == 0.001 })
            }
            y.assertIsEnabled().assertIsNotSelected()
            step.assertIsEnabled().assertIsNotSelected()
            y.performClick().assertIsSelected()
            step.performClick().assertIsSelected()
            runOnIdle { samples.clear() }
            wheel.performTouchInput {
                down(center + Offset(60f, 0f))
                moveTo(center + Offset(60f, 48f))
                up()
            }
            runOnIdle {
                assertTrue(samples.isNotEmpty())
                assertEquals(setOf("Y" to 0.01), samples.map { it.first to it.second }.toSet())
            }
            assertTrue(fixture.transport.drainWrites().all { it == "?" || it == "\u0087" })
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
