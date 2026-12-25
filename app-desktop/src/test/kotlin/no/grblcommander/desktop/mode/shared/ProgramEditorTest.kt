package no.grblcommander.desktop.mode.shared

import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.text.TextRange
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import no.grblcommander.desktop.filesystem.TestFile
import no.grblcommander.desktop.filesystem.TestFolder
import no.grblcommander.desktop.mode.ControllerFixture
import no.grblcommander.desktop.mode.mdi.MdiMode
import no.grblcommander.desktop.mode.program.Editor
import no.grblcommander.desktop.mode.program.ProgramTestShell
import no.grblcommander.desktop.ui.LocalController
import no.grblcommander.desktop.ui.components.controls.editor.highlightedLine
import no.grblcommander.desktop.ui.layout.AppShell
import no.grblcommander.desktop.ui.layout.ShellState
import no.grblcommander.desktop.ui.navigation.Screen
import no.grblcommander.desktop.ui.navigation.ScreenStack
import no.grblcommander.desktop.ui.navigation.ScreenStackHost
import no.grblcommander.desktop.ui.runAtScreenshotSizes
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.StringSelection
import java.awt.datatransfer.Transferable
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
    fun retainsPresentationSelectionAndKeypadsAcrossModeChanges() = runAtScreenshotSizes { screenshot ->
        ControllerFixture().use { fixture ->
            val root = TestFolder("Jobs", writable = true)
            val editor = Editor({ emptyList() }, MutableStateFlow(root), fixture.controller)
            val source = (1..10_000).joinToString("\n") {
                when (it) {
                    5001 -> "(Finishing pass)"
                    5002 -> "o51 if [#<depth> LT 0]"
                    5004 -> "o51 endif ; done"
                    else -> "G1X${it}Y20F500"
                }
            }
            editor.load(TestFile("plate.nc", root, source, writable = true))
            val program = ScreenStack(editor)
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
            onNodeWithTag("gcode-buffer").performScrollToIndex(5000)
            onNodeWithTag("gcode-scrollbar").assertIsDisplayed()
            val line = onNodeWithTag("gcode-line-5003")
            line.assertIsDisplayed().assertTextContains("G1 X5003 Y20 F500")
            onNodeWithTag("softkey-R8").performClick().assertIsSelected()
            onNodeWithTag("softkey-R5").performClick()
            line.assertTextContains("G1X5003Y20F500")
            onNodeWithTag("softkey-R8").performClick().assertIsNotSelected()
            line.performClick()
            onNodeWithTag("softkey-R4").performClick()
            onNodeWithTag("softkey-R5").performClick()
            line.assertIsSelected()
            onNodeWithTag("softkey-R8").performClick().assertIsSelected()
            onNodeWithTag("softkey-R6").performClick().assertIsNotSelected()
            onNodeWithTag("softkey-R7").performClick().assertIsNotSelected()
            onNodeWithTag("softkey-R1").assertIsSelected().performClick().assertIsNotSelected()
            highlightedLine(5003)
            screenshot("program-presentation")
            runOnIdle { active = other }
            onNodeWithText("Other mode").assertExists()
            runOnIdle { active = program }
            onNodeWithTag("softkey-R8").assertIsSelected()
            line.assertIsDisplayed().assertIsSelected()
            onNodeWithTag("softkey-R8").performClick().assertIsNotSelected()
            screenshot("program-editor-view")
            edit.performClick().assertIsSelected()
            input.performTextReplacement("G1X5003Y25F500")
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
            input.assertTextContains("G1X5003Y25F500")
            input.assert(SemanticsMatcher.expectValue(SemanticsProperties.TextSelectionRange, TextRange(1)))
            onNodeWithTag("keypad-NUM+-15").performClick()
            onNodeWithTag("softkey-R8").performClick().assertIsSelected()
            onNodeWithTag("softkey-R1").assertIsNotSelected().performClick().assertIsSelected()
            onNodeWithTag("softkey-R5").performClick()
            onNodeWithTag("softkey-R6").performClick().assertIsSelected()
            onNodeWithTag("softkey-R7").performClick().assertIsSelected()
            onNodeWithTag("softkey-R8").performClick().assertIsNotSelected()
            highlightedLine(5003)
            screenshot("program-editor-edit")
            line.performClick().assertIsSelected()
            input.performTextReplacement("G1X5003Y30F500")
            input.performTextInputSelection(TextRange(7, 10))
            val tools = onNodeWithTag("softkey-F8")
            tools.assert(hasText("Edit tools")).performClick().assertIsSelected()
            val select = onNodeWithTag("softkey-F1").assert(hasText("Select lines"))
            val copy = onNodeWithTag("softkey-F2").assert(hasText("Copy"))
            for (slot in 3..7) onNodeWithTag("softkey-F$slot").assertIsNotEnabled()
            screenshot("program-edit-tools")
            select.performClick().assertIsSelected()
            copy.assertIsNotEnabled()
            onNodeWithTag("gcode-line-5001").performClick()
            onNodeWithTag("gcode-line-5004").performClick()
            copy.assertIsEnabled()
            line.assertIsSelected()
            input.assertTextContains("G1X5003Y30F500")
            input.assert(SemanticsMatcher.expectValue(SemanticsProperties.TextSelectionRange, TextRange(7, 10)))
            screenshot("program-copy-lines")
            select.performClick().assertIsNotSelected()
            copy.assertIsNotEnabled()
            line.assertIsSelected()
            onNodeWithTag("gcode-buffer").performScrollToIndex(0)
            select.performClick()
            onNodeWithTag("gcode-line-1").performClick()
            onNodeWithTag("gcode-buffer").performScrollToIndex(9999)
            onNodeWithTag("gcode-line-10000").performClick()
            copy.assertTextContains("Copy\n(10000)")
            onNodeWithTag("gcode-line-9999").assert(
                SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Selected for copy"),
            )
            onNodeWithTag("softkey-R8").performClick().assertIsSelected()
            tools.performClick().assertIsNotSelected()
            onNodeWithTag("softkey-R8").assertIsSelected()
            select.assertTextContains("Cycle Start", substring = true)
            copy.assertTextContains("Feed Hold", substring = true)
            tools.performClick()
            select.assert(hasText("Select lines"))
            copy.assertIsNotEnabled()
            input.assertTextContains("G1X5003Y30F500")
        }
    }

    @Test
    fun readOnlyProgramCanCopyWhileMdiOwnsTheOperation() = runAtScreenshotSizes { screenshot ->
        ControllerFixture().use { fixture ->
            fixture.connect()
            val clipboard = ProgramClipboard()
            val file = Editor({ emptyList() }, MutableStateFlow(null), fixture.controller)
            file.load(TestFile("plate.nc", TestFolder("Jobs"), "G90\nG1X5"))
            val program = ScreenStack(file)
            val mdi = ScreenStack(MdiMode(fixture.controller))
            var active by mutableStateOf(mdi)
            setContent {
                CompositionLocalProvider(LocalController provides fixture.controller, LocalClipboard provides clipboard) {
                    ProgramTestShell(active, listOf(mdi, program), ShellState("Program", "Simulated controller", "CONNECTED"))
                }
            }
            val input = onNodeWithTag("gcode-input")
            input.performTextReplacement("G21")
            input.performKeyInput { pressKey(Key.Enter) }
            val tools = onNodeWithTag("softkey-F8")
            waitUntilExactlyOneExists(hasTestTag("softkey-F1") and isEnabled(), timeoutMillis = 5_000)
            onNodeWithTag("softkey-F1").performClick()
            tools.assertIsNotEnabled()
            runOnIdle { active = program }
            onNodeWithTag("softkey-R7").assertIsNotEnabled()
            tools.assertIsEnabled().performClick()
            onNodeWithTag("softkey-F1").performClick()
            onNodeWithTag("gcode-line-1").performClick()
            onNodeWithTag("gcode-line-2").performClick()
            val copy = onNodeWithTag("softkey-F2").assertTextContains("Copy\n(2)").assertIsEnabled()
            highlightedLine(2)
            screenshot("program-copy-during-mdi")
            copy.performClick().assertIsNotEnabled()
            assertEquals("G90\nG1X5", clipboard.nativeClipboard.getData(DataFlavor.stringFlavor))
            runOnIdle { active = mdi }
            tools.assertIsNotEnabled().assertIsNotSelected()
            onNodeWithTag("softkey-F2").assertTextContains("Feed Hold", substring = true)
        }
    }

    private class ProgramClipboard(private val beforeWrite: suspend () -> Unit = {}) : Clipboard {
        override val nativeClipboard = java.awt.datatransfer.Clipboard("Program test").apply {
            setContents(StringSelection("M30"), null)
        }
        override suspend fun getClipEntry() = nativeClipboard.getContents(null)?.let(::ClipEntry)
        override suspend fun setClipEntry(clipEntry: ClipEntry?) {
            beforeWrite()
            nativeClipboard.setContents(clipEntry?.nativeClipEntry as Transferable, null)
        }
    }

    @Test
    fun busyClipboardKeepsReadOnlySelectionForRetry() = runAtScreenshotSizes { screenshot ->
        val retry = CompletableDeferred<Unit>()
        var busy = true
        val clipboard = ProgramClipboard {
            if (busy) throw IllegalStateException("Clipboard busy")
            retry.await()
        }
        ControllerFixture().use { fixture ->
            val root = TestFolder("Jobs")
            val editor = Editor({ emptyList() }, MutableStateFlow(root), fixture.controller)
            editor.load(TestFile("plate.nc", root, "G90\nG1X5"))
            val stack = ScreenStack(editor)
            setContent {
                CompositionLocalProvider(LocalController provides fixture.controller, LocalClipboard provides clipboard) {
                    ProgramTestShell(stack)
                }
            }
            onNodeWithTag("softkey-F8").performClick()
            val select = onNodeWithTag("softkey-F1")
            val copy = onNodeWithTag("softkey-F2")
            select.performClick()
            onNodeWithTag("gcode-line-1").performClick()
            onNodeWithTag("gcode-line-2").performClick()
            copy.performClick()
            val failure = onNodeWithText("Could not copy to clipboard. Try again.")
            failure.assertIsDisplayed()
            assertEquals("M30", clipboard.nativeClipboard.getData(DataFlavor.stringFlavor))
            copy.assertIsEnabled().assertTextContains("Copy\n(2)")
            highlightedLine(2)
            screenshot("program-copy-failed")

            runOnIdle { busy = false }
            copy.performClick()
            select.assertIsSelected()
            runOnIdle { retry.complete(Unit) }
            failure.assertDoesNotExist()
            select.assertIsNotSelected()
            copy.assertIsNotEnabled()
            assertEquals("G90\nG1X5", clipboard.nativeClipboard.getData(DataFlavor.stringFlavor))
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
            highlightedLine(2)
            screenshot("program-insert")
            onNodeWithTag("keypad-NUM+-15").performClick()
            onNodeWithTag("gcode-line-1").performClick()
            input.performTextReplacement("")
            onNodeWithTag("keypad-NUM+-15").performClick()
            onNodeWithTag("gcode-line-2").assertIsSelected()
            input.assertTextContains("M2")
            highlightedLine(2)
            screenshot("program-line-cleared")
            onNodeWithTag("softkey-R4").performClick()
            onNodeWithTag("keypad-NUM+-3").performClick()
            onNodeWithTag("gcode-line-1").assertIsSelected()
            input.assertTextContains("M2")
            highlightedLine(1)
            screenshot("program-line-deleted")
        }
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
