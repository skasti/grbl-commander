package no.grblcommander.desktop.mode.shared

import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.text.TextRange
import kotlinx.coroutines.flow.MutableStateFlow
import no.grblcommander.desktop.mode.ControllerFixture
import no.grblcommander.desktop.mode.program.Editor
import no.grblcommander.desktop.mode.program.ProgramTestShell
import no.grblcommander.desktop.mode.program.TestFile
import no.grblcommander.desktop.mode.program.TestFolder
import no.grblcommander.desktop.ui.LocalController
import no.grblcommander.desktop.ui.layout.AppShell
import no.grblcommander.desktop.ui.layout.ShellState
import no.grblcommander.desktop.ui.navigation.Screen
import no.grblcommander.desktop.ui.navigation.ScreenStack
import no.grblcommander.desktop.ui.navigation.ScreenStackHost
import no.grblcommander.desktop.ui.runAtScreenshotSizes
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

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

    @Test
    fun largeSourceScrollbar() = runAtScreenshotSizes { screenshot ->
        ControllerFixture().use { fixture ->
            val source = (1..10_000).joinToString("\n") { "G1 X$it Y20 F500" }
            val program = loadedProgram(fixture, "large.nc", source)
            setContent {
                CompositionLocalProvider(LocalController provides fixture.controller) { ProgramTestShell(program) }
            }
            onNodeWithTag("gcode-buffer").performScrollToIndex(5000)
            onNodeWithTag("gcode-line-5001").assertIsDisplayed()
            onNodeWithTag("gcode-scrollbar").assertIsDisplayed()
            screenshot("program-editor-scrollbar")
        }
    }

    @Test
    fun retainsPresentationSelectionAndKeypadsAcrossModeChanges() = runAtScreenshotSizes { screenshot ->
        ControllerFixture().use { fixture ->
            val program = loadedProgram(fixture, "plate.nc", "G0X0\nM30")
            val other = ScreenStack(object : Screen<Unit>(Unit) {
                @Composable override fun Content() { Text("Other mode") }
            })
            var active by mutableStateOf(program)
            setContent {
                CompositionLocalProvider(LocalController provides fixture.controller) {
                    ProgramTestShell(active, listOf(program, other))
                }
            }
            val edit = onNodeWithTag("softkey-R7")
            val input = onNodeWithTag("gcode-input")
            input.assertDoesNotExist()
            onNodeWithTag("keypad-CODE-0").assertDoesNotExist()
            onNodeWithTag("gcode-line-1").assertTextContains("G0 X0")
            onNodeWithTag("softkey-R8").performClick().assertIsSelected()
            onNodeWithTag("softkey-R5").performClick()
            onNodeWithTag("gcode-line-1").assertTextContains("G0X0")
            onNodeWithTag("softkey-R8").performClick().assertIsNotSelected()
            onNodeWithTag("softkey-R4").performClick()
            onNodeWithTag("softkey-R4").performClick()
            onNodeWithTag("softkey-R5").performClick()
            onNodeWithTag("gcode-line-2").assertIsSelected()
            onNodeWithTag("softkey-R8").performClick().assertIsSelected()
            onNodeWithTag("softkey-R6").performClick().assertIsNotSelected()
            onNodeWithTag("softkey-R7").performClick().assertIsNotSelected()
            onNodeWithTag("softkey-R1").assertIsSelected().performClick().assertIsNotSelected()
            screenshot("program-presentation")
            runOnIdle { active = other }
            onNodeWithText("Other mode").assertExists()
            runOnIdle { active = program }
            onNodeWithTag("softkey-R8").assertIsSelected()
            onNodeWithTag("gcode-line-2").assertIsSelected()
            onNodeWithTag("softkey-R8").performClick().assertIsNotSelected()
            screenshot("program-editor-view")
            edit.performClick().assertIsSelected()
            input.performTextReplacement("M2")
            input.performTextInputSelection(TextRange(1))
            onNodeWithTag("keypad-CODE-next").performClick()
            onNodeWithTag("keypad-NUM+-next").performClick()
            edit.performClick()
            input.assertDoesNotExist()
            edit.performClick()
            runOnIdle { active = other }
            onNodeWithText("Other mode").assertExists()
            runOnIdle { active = program }
            onNodeWithText("CODE 2/2 ▸").assertExists()
            onNodeWithText("NUM+ 2/2 ▸").assertExists()
            input.assertTextContains("M2")
            input.assert(SemanticsMatcher.expectValue(SemanticsProperties.TextSelectionRange, TextRange(1)))
            onNodeWithTag("keypad-NUM+-15").performClick()
            onNodeWithTag("softkey-R8").performClick().assertIsSelected()
            onNodeWithTag("softkey-R1").assertIsNotSelected().performClick().assertIsSelected()
            onNodeWithTag("softkey-R5").performClick()
            onNodeWithTag("softkey-R6").performClick().assertIsSelected()
            onNodeWithTag("softkey-R7").performClick().assertIsSelected()
            onNodeWithTag("softkey-R8").performClick().assertIsNotSelected()
            screenshot("program-editor-edit")
        }
    }

    @Test
    fun insertClearAndDeleteFromTheKeypad() = runAtScreenshotSizes { screenshot ->
        ControllerFixture().use { fixture ->
            val stack = ScreenStack(Editor({ emptyList() }, MutableStateFlow(null), fixture.controller))
            setContent {
                CompositionLocalProvider(LocalController provides fixture.controller) { ProgramTestShell(stack) }
            }
            onNodeWithTag("softkey-R3").performClick()
            val input = onNodeWithTag("gcode-input")
            input.performTextReplacement("M2")
            onNodeWithTag("keypad-NUM+-15").performClick()
            onNodeWithTag("softkey-R4").performClick()
            onNodeWithTag("softkey-R6").performClick()
            input.performTextReplacement("G90")
            screenshot("program-insert")
            onNodeWithTag("keypad-NUM+-15").performClick()
            onNodeWithTag("gcode-line-1").performClick()
            input.performTextReplacement("")
            onNodeWithTag("keypad-NUM+-15").performClick()
            onNodeWithTag("gcode-line-2").assertIsSelected()
            input.assertTextContains("M2")
            screenshot("program-line-cleared")
            onNodeWithTag("softkey-R4").performClick()
            onNodeWithTag("keypad-NUM+-3").performClick()
            onNodeWithTag("gcode-line-1").assertIsSelected()
            input.assertTextContains("M2")
            screenshot("program-line-deleted")
        }
    }

    private suspend fun loadedProgram(fixture: ControllerFixture, name: String, source: String): ScreenStack {
        val root = TestFolder("Jobs", writable = true)
        val editor = Editor({ emptyList() }, MutableStateFlow(root), fixture.controller)
        editor.load(TestFile(name, root, source, writable = true))
        return ScreenStack(editor)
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
