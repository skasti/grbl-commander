package no.grblcommander.desktop.ui.components.controls.mpg

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.runComposeUiTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import no.grblcommander.desktop.ui.runAtScreenshotSizes

@OptIn(ExperimentalTestApi::class)
class VirtualMpgTest {
    @Test fun `touch keeps its owner beyond the wheel and cannot transfer to another pointer`() = runComposeUiTest {
        var ticks = 0
        val lifecycle = mutableListOf<Boolean>()
        setContent { Wheel(onTicks = { ticks += it }, onActive = { lifecycle += it }) }
        val wheel = onNodeWithTag("wheel")

        wheel.performTouchInput { down(0, center + Offset(60f, 0f)) }
        runOnIdle {
            assertEquals(0, ticks)
            assertEquals(listOf(true), lifecycle)
        }

        wheel.performTouchInput {
            down(1, center + Offset(-60f, 0f))
            moveTo(1, center + Offset(-60f, 45f))
            moveTo(0, center + Offset(60f, 24f))
            moveTo(0, center + Offset(160f, 24f))
        }
        val beforeRelease = runOnIdle { ticks }
        assertTrue(beforeRelease > 6)

        wheel.performTouchInput {
            up(0)
            moveTo(1, center + Offset(-60f, 90f))
            up(1)
        }
        runOnIdle {
            assertEquals(beforeRelease, ticks)
            assertEquals(listOf(true, false), lifecycle)
        }

        wheel.performTouchInput {
            down(center + Offset(60f, 0f))
            moveTo(center + Offset(80f, 0f))
            up()
        }
        runOnIdle { assertEquals(beforeRelease, ticks) }
    }

    @Test fun `primary mouse drag works and disabling the wheel cancels the held pointer`() = runComposeUiTest {
        var ticks = 0
        val lifecycle = mutableListOf<Boolean>()
        var enabled by mutableStateOf(true)
        setContent { Wheel({ ticks += it }, { lifecycle += it }, enabled) }
        val wheel = onNodeWithTag("wheel")
        wheel.performMouseInput {
            moveTo(center + Offset(60f, 0f))
            press()
            moveTo(center + Offset(60f, 24f))
        }
        val beforeDisable = runOnIdle {
            assertTrue(ticks > 0)
            assertEquals(listOf(true), lifecycle)
            enabled = false
            ticks
        }
        runOnIdle {
            assertEquals(listOf(true, false), lifecycle)
            enabled = true
        }
        wheel.performMouseInput {
            moveTo(center + Offset(100f, 24f))
            release()
        }
        runOnIdle { assertEquals(beforeDisable, ticks) }
    }

    @Test fun `isolated fixture shows signed tick count without a machine`() = runAtScreenshotSizes { screenshot ->
        setContent { MpgFixture() }
        onNodeWithText("No controller connected").assertIsDisplayed()
        onNodeWithText("Ticks: 0 · stationary").assertIsDisplayed()
        onNodeWithTag("fixture-mpg").performMouseInput {
            moveTo(center + Offset(60f, 0f))
            press()
            moveTo(center + Offset(60f, 50f))
            release()
        }
        onNodeWithText("Ticks: +3 · clockwise").assertIsDisplayed()
        screenshot("virtual-mpg-ticks")
    }
}

@Composable
private fun Wheel(onTicks: (Int) -> Unit, onActive: (Boolean) -> Unit, enabled: Boolean = true) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        VirtualMpg(onTicks, Modifier.testTag("wheel"), enabled, onActive)
    }
}
