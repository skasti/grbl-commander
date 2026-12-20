package no.grblcommander.desktop.ui.layout

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.click
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runComposeUiTest
import no.grblcommander.desktop.ui.components.controls.mpg.VirtualMpg
import no.grblcommander.desktop.ui.navigation.BottomSoftKeySlot
import no.grblcommander.desktop.ui.navigation.Screen
import no.grblcommander.desktop.ui.navigation.ScreenStack
import no.grblcommander.desktop.ui.navigation.ScreenStackHost
import no.grblcommander.desktop.ui.navigation.SoftKeyDefinition
import no.grblcommander.desktop.ui.navigation.activateSoftKey
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class ShellExclusiveInputTest {
    @Test
    fun `Only the owning pointer passes the shell boundary and held input is not replayed`() = runComposeUiTest {
        var ticks = 0
        var workspaceClicks = 0
        var softkeyCalls = 0
        var ordinaryKeyEvents = 0
        val screen = object : Screen<Unit>(Unit) {
            override val bottomKeys = mapOf(
                BottomSoftKeySlot.F1 to SoftKeyDefinition("Action", action = { softkeyCalls++ }),
            )

            @Composable override fun Content() {
                Column(
                    Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.SpaceAround,
                ) {
                    Button(onClick = { workspaceClicks++ }, Modifier.testTag("ordinary-control")) {
                        Text("Ordinary control")
                    }
                    VirtualMpg({ ticks += it }, Modifier.testTag("wheel")) { exclusivePointer = it }
                }
            }
        }
        val stack = ScreenStack(screen)
        setContent {
            AppShell(ShellState.startup(), { stack }) {
                ScreenStackHost(stack, Modifier.onPreviewKeyEvent { event ->
                    if (event.key == Key.A && event.type == KeyEventType.KeyDown) ordinaryKeyEvents++
                    false
                })
            }
        }
        val wheel = onNodeWithTag("wheel")
        val ordinary = onNodeWithTag("ordinary-control")
        val softkey = onNodeWithTag("softkey-F1")
        val origin = wheel.fetchSemanticsNode().boundsInRoot.topLeft
        val controlPosition = ordinary.fetchSemanticsNode().boundsInRoot.center - origin
        val softkeyPosition = softkey.fetchSemanticsNode().boundsInRoot.center - origin

        wheel.performTouchInput { down(0, center + Offset(60f, 0f)) }
        // This workspace control is deliberately not disabled by the screen.
        ordinary.assertIsEnabled()
        softkey.assertIsNotEnabled()
        runOnIdle { assertFalse(activateSoftKey({ stack }, BottomSoftKeySlot.F1)) }

        wheel.performTouchInput {
            down(1, controlPosition)
            up(1)
            down(2, softkeyPosition)
            up(2)
            down(3, controlPosition)
            moveTo(0, center + Offset(60f, 48f))
            moveTo(0, controlPosition)
        }
        onRoot().performKeyInput {
            keyDown(Key.F1)
            keyDown(Key.A)
        }
        runOnIdle {
            assertTrue(ticks != 0)
            assertEquals(0, workspaceClicks)
            assertEquals(0, softkeyCalls)
            assertEquals(0, ordinaryKeyEvents)
        }

        wheel.performTouchInput { up(0) }
        softkey.assertIsEnabled()
        wheel.performTouchInput { up(3) }
        onRoot().performKeyInput {
            advanceEventTime(1_000)
            keyUp(Key.F1)
            keyUp(Key.A)
        }
        runOnIdle {
            assertEquals(0, workspaceClicks)
            assertEquals(0, softkeyCalls)
            assertEquals(0, ordinaryKeyEvents)
        }
        ordinary.performTouchInput { click() }
        onRoot().performKeyInput {
            pressKey(Key.F1)
            pressKey(Key.A)
        }
        runOnIdle {
            assertEquals(1, workspaceClicks)
            assertEquals(1, softkeyCalls)
            assertEquals(1, ordinaryKeyEvents)
        }
    }
}
