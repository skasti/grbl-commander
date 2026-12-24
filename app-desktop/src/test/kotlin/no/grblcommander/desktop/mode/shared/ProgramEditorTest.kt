package no.grblcommander.desktop.mode.shared

import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.test.*
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import no.grblcommander.desktop.mode.ControllerFixture
import no.grblcommander.desktop.ui.layout.AppShell
import no.grblcommander.desktop.ui.layout.ShellState
import no.grblcommander.desktop.ui.navigation.ScreenStack
import no.grblcommander.desktop.ui.navigation.ScreenStackHost

@OptIn(ExperimentalTestApi::class)
class ProgramEditorTest {
    @Test
    fun editorFitsWithinFortyPercentOfTheWorkspace() = checkLayout(Size(1024f, 720f)) { workspaceWidth ->
        assertTrue(workspaceWidth * 0.4f < 600f)
        workspaceWidth * 0.4f
    }

    @Test
    fun editorStopsAt600DpOnWideScreens() = checkLayout(Size(1680f, 1050f)) { workspaceWidth ->
        assertTrue(workspaceWidth * 0.4f > 600f)
        600f
    }

    private fun checkLayout(size: Size, expectedWidth: (Float) -> Float) = runSkikoComposeUiTest(size = size) {
        ControllerFixture().use { fixture ->
            val editing = mutableStateOf(false)
            val screen = object : ProgramEditor(fixture.controller, "editor") {
                override val commandSource = null

                @Composable
                override fun Content() {
                    Render(readOnly = !editing.value, showKeypads = editing.value) {}
                }
            }
            val stack = ScreenStack(screen)
            setContent {
                AppShell(ShellState.startup(), currentStack = { stack }) {
                    ScreenStackHost(stack)
                }
            }

            fun bounds(tag: String) = onNodeWithTag(tag).assertIsDisplayed().fetchSemanticsNode().boundsInRoot

            val workspace = bounds("editor-workspace")
            val dro = bounds("editor-dro")
            val view = bounds("gcode-buffer")
            val width = expectedWidth(workspace.width)
            assertEquals(width, view.width, absoluteTolerance = 1f)
            assertTrue(view.right < dro.left)
            assertTrue(dro.height >= workspace.height * 0.40f - 1f)
            assertTrue(dro.width >= dro.height * (4f / 3f) - 1.5f)

            runOnIdle { editing.value = true }
            assertEquals(dro, bounds("editor-dro"))
            val buffer = bounds("gcode-buffer")
            val firstLetter = bounds("keypad-CODE-0")
            val lastLetter = bounds("keypad-CODE-3")
            val firstNumber = bounds("keypad-NUM+-0")
            val lastNumber = bounds("keypad-NUM+-3")
            assertEquals(width, buffer.width, absoluteTolerance = 1f)
            assertTrue(buffer.right < firstLetter.left)
            assertEquals(lastNumber.right, dro.right)
            assertEquals(firstLetter.top, firstNumber.top)
            assertEquals(firstLetter.width, firstNumber.left - lastLetter.right)
            assertTrue(dro.bottom < firstNumber.top)
        }
    }
}
