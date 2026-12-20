package no.grblcommander.desktop.ui.components.controls.mpg

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class VirtualMpgTest {
    @Test fun `mouse follows the handle orbit at different wheel sizes`() = runComposeUiTest {
        var ticks = 0
        var diameter by mutableStateOf(240.dp)
        setContent {
            Box(Modifier.fillMaxSize()) {
                VirtualMpg(onTicks = { ticks += it }, modifier = Modifier.size(diameter).testTag("wheel"))
            }
        }
        for (size in listOf(240.dp, 480.dp)) {
            runOnIdle { diameter = size }
            onNodeWithTag("wheel").performMouseInput {
                val handle = Offset(center.x * 0.47f, center.y * 0.32f)
                moveTo(center + handle)
                press()
                for (step in 1..120) {
                    val angle = step * PI / 60
                    val x = handle.x * cos(angle) - handle.y * sin(angle)
                    val y = handle.x * sin(angle) + handle.y * cos(angle)
                    moveTo(center + Offset(x.toFloat(), y.toFloat()))
                }
                release()
            }
            runOnIdle {
                // Initial direction acquisition consumes half a tick.
                assertTrue(ticks in 39..40, "$size produced $ticks ticks")
                ticks = 0
            }
        }
    }

    @Test fun `touch keeps its owner beyond the wheel and cannot transfer to another pointer`() = runComposeUiTest {
        var ticks = 0
        var movements = 0
        val lifecycle = mutableListOf<Boolean>()
        setContent {
            Wheel(onTicks = { ticks += it }, onActive = { lifecycle += it }, onPointerMoved = { movements++ })
        }
        val wheel = onNodeWithTag("wheel")

        wheel.performTouchInput { down(0, center + Offset(60f, 0f)) }
        runOnIdle {
            assertEquals(0, ticks)
            assertEquals(0, movements)
            assertEquals(listOf(true), lifecycle)
        }

        wheel.performTouchInput {
            down(1, center + Offset(-60f, 0f))
            moveTo(1, center + Offset(-60f, 45f))
            moveTo(0, center + Offset(60f, 2f))
        }
        runOnIdle {
            assertEquals(0, ticks)
            assertEquals(1, movements)
        }

        wheel.performTouchInput {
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
            assertEquals(3, movements)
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
}

@Composable
private fun Wheel(
    onTicks: (Int) -> Unit,
    onActive: (Boolean) -> Unit,
    enabled: Boolean = true,
    onPointerMoved: () -> Unit = {},
) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        VirtualMpg(onTicks, Modifier.testTag("wheel"), enabled, onPointerMoved) { onActive(it != null) }
    }
}
