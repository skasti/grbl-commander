package no.grblcommander.desktop.ui.components.controls.editor

import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.pointer.PointerKeyboardModifiers
import androidx.compose.ui.platform.*
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import no.grblcommander.desktop.ui.components.controls.KeyCluster
import no.grblcommander.desktop.ui.components.controls.KeyClusterState
import no.grblcommander.desktop.ui.components.controls.Keymaps
import no.grblcommander.desktop.ui.components.controls.KeypadAction
import no.grblcommander.desktop.ui.layout.LocalGridUnit
import no.grblcommander.desktop.ui.navigation.RightSoftKeySlot
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.StringSelection
import kotlin.test.*
import kotlin.time.TimeSource

@OptIn(ExperimentalTestApi::class)
class GCodeEditorTest {
    @Test
    fun copyRangePreservesSourceAndDraftAcrossDisplayChanges() {
        val lines = listOf("G90", "  G1X10  ", "", "(note)", "M30")
        val editor = GCodeEditor(lines)
        editor.selectLine(1)
        val draft = TextFieldValue("G91", TextRange(1, 2))
        editor.edit(draft)
        editor.toggleSelection()
        assertNull(editor.selectedSourceText())
        editor.markLine(4)
        editor.markLine(2)
        repeat(2) {
            assertEquals("  G1X10  \n\n(note)", editor.selectedSourceText())
            editor.toggleFormat()
            editor.readOnly = !editor.readOnly
        }
        editor.markLine(4)
        assertEquals("(note)", editor.selectedSourceText())
        editor.clearSelection()
        assertEquals(1, editor.selectedLine)
        assertEquals(draft, editor.input)
        assertEquals(lines, editor.source)
        editor.markLine(5, fromEditLine = true)
        editor.commit()
        assertFalse(editor.selecting)
        assertEquals(listOf("G91") + lines.drop(1), editor.source)
        editor.markLine(5)
        editor.replaceSource(emptyList())
        assertNull(editor.selectedSourceText())
        assertFalse(editor.selecting)
    }

    private fun editorTest(
        initialSource: List<String> = emptyList(),
        decorations: () -> GCodeLineDecorations = { GCodeLineDecorations() },
        clipboardText: String? = null,
        onCopy: (String) -> Unit = {},
        block: ComposeUiTest.(GCodeEditor) -> Unit,
    ) = runComposeUiTest {
        val editor = GCodeEditor(initialSource)
        val clipboard = object : Clipboard {
            override val nativeClipboard = java.awt.datatransfer.Clipboard("G-code editor test").apply {
                clipboardText?.let { setContents(StringSelection(it), null) }
            }
            override suspend fun getClipEntry() = nativeClipboard.getContents(null)?.let(::ClipEntry)
            override suspend fun setClipEntry(clipEntry: ClipEntry?) {
                nativeClipboard.setContents(clipEntry?.nativeClipEntry as? java.awt.datatransfer.Transferable
                    ?: StringSelection(""), null)
                onCopy(nativeClipboard.getData(DataFlavor.stringFlavor) as String)
            }
        }
        setContent {
            CompositionLocalProvider(LocalClipboard provides clipboard) {
                MaterialTheme {
                    Row(Modifier.requiredSize(880.dp, 440.dp)) {
                        editor.Render(Modifier.weight(1f).fillMaxHeight(), decorations())
                        Column(Modifier.width(500.dp)) {
                            OutlinedTextField("", {}, Modifier.testTag("other-input"))
                            val letters = remember { KeyClusterState(Keymaps.code) }
                            val numbers = remember { KeyClusterState(Keymaps.numPlus) }
                            Row(horizontalArrangement = Arrangement.spacedBy(LocalGridUnit.current)) {
                                KeyCluster(letters, editor::onKeypadAction)
                                KeyCluster(numbers, editor::onKeypadAction)
                            }
                        }
                    }
                }
            }
        }
        block(editor)
    }

    @Test
    fun shiftClickDoesNotAffectRowActivationAfterCancellation() = runComposeUiTest {
        val editor = GCodeEditor(listOf("G90", "G1X5", "M30"))
        var shift = false
        setContent {
            val window = object : WindowInfo by LocalWindowInfo.current {
                override val keyboardModifiers get() = PointerKeyboardModifiers(isShiftPressed = shift)
            }
            CompositionLocalProvider(LocalWindowInfo provides window) {
                MaterialTheme { editor.Render(Modifier.requiredSize(400.dp, 320.dp)) }
            }
        }
        onNodeWithTag("gcode-line-1").performClick()
        runOnIdle { shift = true }
        onNodeWithTag("gcode-line-3").performMouseInput { click() }
        runOnIdle {
            assertEquals("G90\nG1X5\nM30", editor.selectedSourceText())
            shift = false
        }
        onNodeWithTag("gcode-input").performKeyInput { pressKey(Key.Escape) }
        runOnIdle { assertFalse(editor.selecting) }
        onNodeWithTag("gcode-line-2").performSemanticsAction(SemanticsActions.OnClick) { it() }
        runOnIdle {
            assertFalse(editor.selecting)
            assertEquals(2, editor.selectedLine)
        }
    }

    @Test
    fun executionClearsTheRangeAndBlocksCopyInputsButKeepsNavigation() = runComposeUiTest {
        val editor = GCodeEditor(List(60) { "X$it" })
        val window = object : WindowInfo {
            override val isWindowFocused = true
            override val keyboardModifiers = PointerKeyboardModifiers(isShiftPressed = true)
        }
        setContent {
            CompositionLocalProvider(LocalWindowInfo provides window) {
                MaterialTheme { editor.Render(Modifier.requiredSize(400.dp, 320.dp)) }
            }
        }
        runOnIdle {
            editor.selectLine(1)
            editor.markLine(3, fromEditLine = true)
            assertTrue(editor.softKeys.copy.enabled())
            editor.updateAccess(readOnly = false, editingLocked = true)
            assertFalse(editor.selecting)
            assertNull(editor.selectedSourceText())
            assertFalse(editor.softKeys.selectLines.enabled())
            assertFalse(editor.softKeys.copy.enabled())
            editor.toggleSelection()
            assertFalse(editor.selecting)
        }
        onNodeWithTag("gcode-line-2").performMouseInput { click() }
        onNodeWithTag("gcode-line-2").assertIsSelected()
        val buffer = onNodeWithTag("gcode-buffer")
        buffer.performKeyInput {
            keyDown(Key.ShiftLeft)
            pressKey(Key.DirectionDown)
            keyUp(Key.ShiftLeft)
            keyDown(Key.CtrlLeft)
            pressKey(Key.C)
            keyUp(Key.CtrlLeft)
        }
        runOnIdle { assertFalse(editor.selecting) }
        buffer.performKeyInput { pressKey(Key.DirectionDown) }
        onNodeWithTag("gcode-line-3").assertIsSelected()
        buffer.performScrollToIndex(59)
        onNodeWithTag("gcode-line-60").assertIsDisplayed()
        runOnIdle {
            editor.updateAccess(readOnly = true, editingLocked = false)
            assertTrue(editor.softKeys.selectLines.enabled())
            assertNull(editor.selectedSourceText())
        }
    }

    @Test
    fun copyWithTouchAndKeyboardRespectsInputSelectionAndReadOnly() {
        val copies = mutableListOf<String>()
        val lines = listOf("  G1X1", "", "(comment)", "M30")
        editorTest(lines, onCopy = { copies.add(it) }) { editor ->
            val input = onNodeWithTag("gcode-input")
            onNodeWithTag("gcode-line-4").performClick()
            input.performTextReplacement("draft")
            input.performTextInputSelection(TextRange(1, 4))
            runOnIdle {
                assertEquals(TextRange(1, 4), editor.input.selection)
                editor.toggleSelection()
            }
            onNodeWithTag("gcode-line-3").performClick()
            onNodeWithTag("gcode-line-1").performClick()
            runOnIdle { assertEquals(TextRange(1, 4), editor.input.selection) }
            fun copyShortcut() = onNodeWithTag("gcode-buffer").performKeyInput {
                keyDown(Key.CtrlLeft)
                pressKey(Key.C)
                keyUp(Key.CtrlLeft)
            }
            copyShortcut()
            waitForIdle()
            assertEquals(listOf("raf"), copies)
            runOnIdle { editor.softKeys.copy.action!!.invoke() }
            waitForIdle()
            assertEquals("  G1X1\n\n(comment)", copies.last())
            assertFalse(editor.selecting)
            assertEquals(TextFieldValue("draft", TextRange(1, 4)), editor.input)
            runOnIdle {
                editor.readOnly = true
                editor.toggleFormat()
                editor.toggleSelection()
            }
            val buffer = onNodeWithTag("gcode-buffer")
            buffer.performKeyInput {
                keyDown(Key.ShiftLeft)
                pressKey(Key.DirectionUp)
                pressKey(Key.DirectionUp)
                pressKey(Key.DirectionUp)
                keyUp(Key.ShiftLeft)
            }
            copyShortcut()
            waitForIdle()
            assertEquals(lines.joinToString("\n"), copies.last())
            assertEquals(lines, editor.source)
            assertEquals(4, editor.selectedLine)
            assertFalse(editor.selecting)
            runOnIdle { editor.toggleSelection() }
            buffer.performKeyInput { pressKey(Key.Escape) }
            runOnIdle { assertFalse(editor.selecting) }
        }
    }

    @Test fun `wrapped source stays aligned across a digit boundary`() {
        val wrapped = "; " + "long comment ".repeat(6)
        editorTest(
            List(10000) { if (it == 9998) wrapped else "X$it" },
            decorations = { GCodeLineDecorations(sentLine = 9999) },
        ) { editor ->
            runOnIdle { editor.lastLine() }
            fun bounds(text: String) = onNode(
                hasText(text) and hasAnyAncestor(hasTestTag("gcode-buffer")), useUnmergedTree = true,
            ).fetchSemanticsNode().boundsInRoot
            val comment = bounds(wrapped)
            val last = bounds("X9999")
            assertTrue(comment.height > last.height)
            assertEquals(comment.left, last.left)
            val marker = bounds("↳")
            assertTrue(bounds("9999").right <= marker.left && marker.right <= comment.left)
            assertEquals(comment.top, marker.top)
            assertEquals(comment.top, bounds("9999").top)
            assertEquals(last.top, bounds("10000").top)
        }
    }

    @Test fun `the keypad delivers the first mouse letter without prior hover`() = editorTest { _ ->
        onNodeWithTag("keypad-CODE-2").performMouseInput { click() }
        onNodeWithTag("gcode-input").assert(
            SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString("G")),
        )
    }

    @Test fun `clearing and deleting an inserted row preserves the following source and selection`() =
        editorTest(listOf("M2")) { editor ->
            onNodeWithTag("gcode-line-1").performClick()
            runOnIdle { editor.insertAbove() }
            val input = onNodeWithTag("gcode-input")
            input.performTextReplacement("G90")
            onNodeWithTag("keypad-NUM+-15").performClick()
            runOnIdle { assertEquals(listOf("G90", "M2"), editor.source) }

            onNodeWithTag("gcode-line-1").performClick()
            input.performTextReplacement("")
            onNodeWithTag("keypad-NUM+-15").performClick()
            runOnIdle { assertEquals(listOf("", "M2"), editor.source) }
            onNodeWithTag("gcode-line-2").assertIsSelected()
            input.assertTextContains("M2")

            onNodeWithTag("gcode-line-1").performClick()
            onNodeWithTag("keypad-NUM+-3").performClick()
            runOnIdle { assertEquals(listOf("M2"), editor.source) }
            onNodeWithTag("gcode-line-1").assertIsSelected()
            input.assertTextContains("M2")
        }

    @Test fun `Enter appends an empty row and can clear a selected row`() = editorTest(listOf("M2")) { editor ->
        val input = onNodeWithTag("gcode-input")
        input.performKeyInput { pressKey(Key.Enter) }
        runOnIdle { assertEquals(listOf("M2", ""), editor.source) }
        onNodeWithTag("gcode-line-1").performClick()
        input.performTextReplacement("")
        input.performKeyInput { pressKey(Key.Enter) }
        runOnIdle { assertEquals(listOf("", ""), editor.source) }
    }

    @Test fun `clearing a row advances to the next row and clearing the last restores the draft`() =
        editorTest(List(50) { "X$it" }) { editor ->
            val input = onNodeWithTag("gcode-input")
            input.performTextReplacement("M30")
            runOnIdle { editor.selectLine(20) }
            input.performTextReplacement("")
            input.performKeyInput { pressKey(Key.Enter) }
            onNodeWithTag("gcode-line-21").assertIsDisplayed().assertIsSelected()
            input.assertTextContains("X20").assertIsFocused()
            runOnIdle {
                assertEquals("", editor.source[19])
                assertEquals(50, editor.source.size)
                editor.selectLine(50)
            }
            input.performTextReplacement("")
            onNodeWithTag("keypad-NUM+-15").performClick()
            input.assertTextContains("M30")
            runOnIdle {
                assertEquals("", editor.source.last())
                assertNull(editor.selectedLine)
            }
        }

    @Test fun `Backspace removes only an already empty selection and restores the draft after the last row`() =
        editorTest(listOf("G90", "X", "M2")) { editor ->
            val input = onNodeWithTag("gcode-input")
            val backspace = onNodeWithTag("keypad-NUM+-3")
            input.performTextReplacement("G1")
            onNodeWithTag("gcode-line-2").performClick()
            input.performKeyInput { pressKey(Key.Backspace) }
            runOnIdle {
                assertEquals("", editor.input.text)
                assertEquals(listOf("G90", "X", "M2"), editor.source)
            }
            input.performKeyInput { pressKey(Key.Backspace) }
            onNodeWithTag("gcode-line-1").assertIsSelected()
            input.assertTextContains("G90")
            runOnIdle { assertEquals(listOf("G90", "M2"), editor.source) }
            input.performTextReplacement("")
            backspace.performClick()
            onNodeWithTag("gcode-line-1").assertIsSelected()
            input.assertTextContains("M2")
            backspace.performClick()
            input.assertTextContains("M")
            input.performTextReplacement("")
            backspace.performClick()
            input.assertTextContains("G1").assertIsFocused()
            runOnIdle {
                assertTrue(editor.source.isEmpty())
                assertNull(editor.selectedLine)
            }
        }

    @Test fun `Backspace leaves read-only rows and empty new-line input alone`() {
        val editor = GCodeEditor(listOf(""))
        editor.onKeypadAction(KeypadAction.Backspace)
        assertNull(editor.selectedLine)
        editor.selectLine(1)
        editor.readOnly = true
        editor.onKeypadAction(KeypadAction.Backspace)
        assertEquals(listOf(""), editor.source)
        assertEquals(1, editor.selectedLine)
    }

    @Test fun `navigation keeps one row of context and taps leave the viewport alone`() =
        editorTest(List(60) { if (it == 10) "G1 X1 ".repeat(12) else "X$it" }) { editor ->
            val buffer = onNodeWithTag("gcode-buffer")
            fun fullyVisible() = runOnIdle {
                val layout = editor.listState.layoutInfo
                layout.visibleItemsInfo.filter {
                    it.offset >= layout.viewportStartOffset && it.offset + it.size <= layout.viewportEndOffset
                }.map { it.index + 1 }
            }
            fun position() = runOnIdle {
                editor.listState.firstVisibleItemIndex to editor.listState.firstVisibleItemScrollOffset
            }
            runOnIdle { editor.readOnly = true }
            buffer.performScrollToIndex(10)
            val initial = position()
            assertEquals(11, fullyVisible().first())
            onNodeWithTag("gcode-line-11").performClick()
            assertEquals(initial, position())
            runOnIdle { editor.nextLine() }
            assertEquals(initial, position())
            runOnIdle { editor.previousLine() }
            assertEquals(10, fullyVisible().first())
            onNodeWithTag("gcode-line-11").assertIsSelected()
            val last = fullyVisible().last()
            onNodeWithTag("gcode-line-${last - 1}").performClick()
            runOnIdle { editor.nextLine() }
            assertEquals(last + 1, fullyVisible().last())
            onNodeWithTag("gcode-line-$last").assertIsSelected()
            val before = position()
            runOnIdle { editor.previousLine() }
            assertEquals(before, position())
            buffer.performScrollToIndex(0)
            onNodeWithTag("gcode-line-2").performClick()
            runOnIdle { editor.previousLine() }
            assertEquals(1, fullyVisible().first())
            onNodeWithTag("gcode-line-1").assertIsSelected()
        }

    @Test fun `physical navigation uses the editor selection in editable and read-only mode`() =
        editorTest(List(60) { "X${it + 1}" }) { editor ->
            val input = onNodeWithTag("gcode-input")
            input.performTextReplacement("G90")
            input.performKeyInput { pressKey(Key.DirectionUp) }
            onNodeWithTag("gcode-line-60").assertIsSelected().assertIsDisplayed()
            input.performKeyInput { pressKey(Key.DirectionUp) }
            input.assertTextContains("X59")
            input.performKeyInput { pressKey(Key.DirectionDown) }
            input.assertTextContains("X60")
            input.performKeyInput { pressKey(Key.DirectionDown) }
            input.assertTextContains("G90")
            fun SemanticsNodeInteraction.ctrl(key: Key) = performKeyInput {
                keyDown(Key.CtrlLeft)
                pressKey(key)
                keyUp(Key.CtrlLeft)
            }
            input.ctrl(Key.Home)
            onNodeWithTag("gcode-line-1").assertIsSelected().assertIsDisplayed()
            input.ctrl(Key.MoveEnd)
            onNodeWithTag("gcode-line-60").assertIsSelected().assertIsDisplayed()
            runOnIdle { editor.readOnly = true }
            val buffer = onNodeWithTag("gcode-buffer").assertIsFocused()
            buffer.ctrl(Key.Home)
            onNodeWithTag("gcode-line-1").assertIsSelected().assertIsDisplayed()
            buffer.performKeyInput { pressKey(Key.DirectionDown) }
            onNodeWithTag("gcode-line-2").assertIsSelected()
            buffer.performKeyInput { pressKey(Key.DirectionUp) }
            onNodeWithTag("gcode-line-1").assertIsSelected()
            buffer.ctrl(Key.MoveEnd)
            onNodeWithTag("gcode-line-60").assertIsSelected().assertIsDisplayed()
            runOnIdle { editor.replaceSource(emptyList()) }
            buffer.ctrl(Key.Home)
            buffer.ctrl(Key.MoveEnd)
            runOnIdle { assertNull(editor.selectedLine) }
        }

    @Test fun `invalid replacement preserves the saved row and draft`() = editorTest { editor ->
        val input = onNodeWithTag("gcode-input")
        assertFalse(editor.softKeys.previousLine.enabled())
        assertFalse(editor.softKeys.nextLine.enabled())
        input.performTextInput("N20 G0 X1")
        input.performKeyInput { pressKey(Key.Enter) }
        onNodeWithTag("gcode-line-1").performClick().assertIsSelected()
        assertFalse(editor.softKeys.previousLine.enabled())
        input.performTextReplacement("!")
        onNodeWithTag("keypad-NUM+-15").performClick()
        onNodeWithTag("gcode-line-1").assertTextContains("N20 G0 X1")
        input.assert(SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString("!")))
        onNodeWithText("Use one ASCII line without embedded real-time commands").assertExists()
        runOnIdle { editor.softKeys.nextLine.action?.invoke() }
        input.assert(SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString("")))
        runOnIdle { editor.softKeys.previousLine.action?.invoke() }
        input.assert(SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString("N20 G0 X1")))
    }

    @Test fun `a custom validator can replace or extend GRBL framing validation`() {
        val permissive = GCodeEditor(validate = { null })
        permissive.edit(TextFieldValue("(Is this line required?)"))
        permissive.commit()
        assertEquals(listOf("(Is this line required?)"), permissive.source)

        val extended = GCodeEditor(validate = { line ->
            GCodeEditor.validateGrblLine(line) ?: if (line == "M2") "Program end is reserved" else null
        })
        extended.edit(TextFieldValue("?"))
        extended.commit()
        assertEquals("Use one ASCII line without embedded real-time commands", extended.error)
        extended.edit(TextFieldValue("M2"))
        extended.commit()
        assertEquals("Program end is reserved", extended.error)
        assertTrue(extended.source.isEmpty())
        extended.edit(TextFieldValue("G90"))
        extended.commit()
        assertEquals(listOf("G90"), extended.source)
    }

    @Test fun `browsing and deselecting return to the unfinished new line and caret`() = editorTest { editor ->
        val input = onNodeWithTag("gcode-input")
        for (line in listOf("G90", "M2")) {
            input.performTextInput(line)
            input.performKeyInput { pressKey(Key.Enter) }
        }
        input.performTextInput("G X1")
        input.performKeyInput { pressKey(Key.Home); pressKey(Key.DirectionRight) }
        runOnIdle { editor.softKeys.previousLine.action?.invoke() }
        runOnIdle { editor.softKeys.previousLine.action?.invoke() }
        runOnIdle { editor.softKeys.nextLine.action?.invoke() }
        runOnIdle { editor.softKeys.nextLine.action?.invoke() }
        input.performTextInput("1")
        onNodeWithTag("gcode-line-1").performClick()
        input.performTextReplacement("G91")
        input.performKeyInput { pressKey(Key.Enter) }
        onNodeWithTag("gcode-line-1").assertTextContains("G91").assertIsNotSelected()
        input.assert(SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString("G1 X1")))
        input.assert(SemanticsMatcher.expectValue(SemanticsProperties.TextSelectionRange, TextRange(2)))
        onNodeWithTag("gcode-line-2").performClick()
        onNodeWithTag("gcode-line-1").performClick().performClick()
        input.assert(SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString("G1 X1")))
        input.performKeyInput { pressKey(Key.Enter) }
        onNodeWithTag("gcode-line-3").assertTextContains("G1 X1")
        onNodeWithTag("gcode-line-3").performClick().assertIsSelected()
        input.performTextReplacement("G0 X99")
        onNodeWithTag("gcode-buffer").performTouchInput { click(Offset(center.x, height - 8f)) }
        onNodeWithTag("gcode-line-3").assertTextContains("G1 X1").assertIsNotSelected()
        input.assert(SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString("")))
    }

    @Test fun `read-only mode expands the list and restores drafts and carets`() = editorTest(
        initialSource = List(40) { "X${it + 1}" },
        clipboardText = "G X1",
    ) { editor ->
        val input = onNodeWithTag("gcode-input")
        val buffer = onNodeWithTag("gcode-buffer")
        val editableHeight = buffer.fetchSemanticsNode().boundsInRoot.height
        input.paste()
        input.performKeyInput { pressKey(Key.Home); pressKey(Key.DirectionRight) }
        onNodeWithTag("gcode-line-1").performClick().assertIsSelected()
        input.performTextReplacement("G1 X20")
        input.performKeyInput { pressKey(Key.Home); pressKey(Key.DirectionRight) }

        runOnIdle { editor.readOnly = true }
        input.assertDoesNotExist()
        assertTrue(buffer.fetchSemanticsNode().boundsInRoot.height > editableHeight)
        onNodeWithTag("gcode-line-1").assertIsSelected()
        val otherInput = onNodeWithTag("other-input").performClick().assertIsFocused()
        onNodeWithTag("keypad-CODE-2").performClick()
        onNodeWithTag("keypad-NUM+-15").performClick()
        otherInput.assertIsFocused()
        runOnIdle {
            editor.onKeypadAction(KeypadAction.Backspace)
            assertEquals("X1", editor.source.first())
        }

        runOnIdle { editor.readOnly = false }
        onNodeWithTag("gcode-line-1").assertIsSelected()
        input.assertIsFocused()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString("G1 X20")))
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.TextSelectionRange, TextRange(1)))
        onNodeWithTag("gcode-line-1").performClick()
        runOnIdle { assertNull(editor.selectedLine) }
        onNodeWithTag("gcode-line-1").assertIsDisplayed()
        input.assert(SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString("G X1")))
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.TextSelectionRange, TextRange(1)))
    }

    @Test fun `read-only inspection supports scrolling navigation and source replacement`() = editorTest(
        initialSource = List(40) { "X${it + 1}" },
    ) { editor ->
        val input = onNodeWithTag("gcode-input")
        runOnIdle { editor.readOnly = true }
        input.assertDoesNotExist()

        onNodeWithTag("gcode-buffer").performScrollToIndex(14)
        onNodeWithTag("gcode-line-15").assertIsDisplayed().performClick().assertIsSelected()
        runOnIdle { editor.softKeys.previousLine.action?.invoke() }
        onNodeWithTag("gcode-line-14").assertIsDisplayed().assertIsSelected()
        runOnIdle { editor.softKeys.nextLine.action?.invoke() }
        onNodeWithTag("gcode-line-15").assertIsDisplayed().assertIsSelected()
        input.assertDoesNotExist()

        val replacement = mutableListOf("  (header) ", "#2 = 3", "", "%", "!")
        runOnIdle {
            editor.replaceSource(replacement)
            replacement.clear()
            assertEquals(listOf("  (header) ", "#2 = 3", "", "%", "!"), editor.source)
            assertNull(editor.selectedLine)
        }
        onNodeWithTag("gcode-line-1").assertIsDisplayed().assertIsNotSelected()
        input.assertDoesNotExist()

        runOnIdle { editor.readOnly = false }
        input.assertIsFocused()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString("")))
        input.performTextInput("M2")
        input.performKeyInput { pressKey(Key.NumPadEnter) }
        input.performTextInput("G90")
        onNodeWithTag("keypad-NUM+-15").performClick()
        runOnIdle { assertEquals(listOf("  (header) ", "#2 = 3", "", "%", "!", "M2", "G90"), editor.source) }
    }

    private fun SemanticsNodeInteraction.paste() = performKeyInput {
        keyDown(Key.CtrlLeft)
        pressKey(Key.V)
        keyUp(Key.CtrlLeft)
    }

    @Test fun `dragging the scrollbar preserves the selected draft and follows the next execution update`() {
        val markers = mutableStateOf(GCodeLineDecorations(executingLine = 1))
        editorTest(List(10_000) { "G1 X$it" }, { markers.value }) { editor ->
            onNodeWithTag("gcode-line-2").performClick()
            onNodeWithTag("gcode-input").performTextReplacement("G1 X42")
            val draft = runOnIdle { editor.input }
            val scrollbar = onNodeWithTag("gcode-scrollbar")
            val buffer = onNodeWithTag("gcode-buffer").fetchSemanticsNode().boundsInRoot
            assertEquals(buffer.right, scrollbar.fetchSemanticsNode().boundsInRoot.left)
            scrollbar.performMouseInput {
                moveTo(Offset(center.x, 10f))
                press()
                moveTo(center)
                release()
            }
            runOnIdle {
                assertTrue(editor.listState.firstVisibleItemIndex > 1000)
                assertEquals(2, editor.selectedLine)
                assertEquals(draft, editor.input)
                markers.value = GCodeLineDecorations(executingLine = 3)
            }
            onNodeWithTag("gcode-line-3").assertIsDisplayed()
            onNodeWithTag("gcode-executing-line", useUnmergedTree = true).assertIsDisplayed()
        }
    }

    @Test fun `follow centers the executing row independently of selection and marker visibility`() {
        val markers = mutableStateOf(GCodeLineDecorations())
        editorTest(List(120) { if (it == 59) "G1 X1 ".repeat(40) else "M2" }, { markers.value }) { editor ->
            val follow = editor.presentationKeys.getValue(RightSoftKeySlot.R1)
            fun assertCentered(line: Int) {
                val buffer = onNodeWithTag("gcode-buffer").fetchSemanticsNode().boundsInRoot
                val row = onNodeWithTag("gcode-line-$line").fetchSemanticsNode().boundsInRoot
                assertEquals(buffer.center.y, row.center.y, 1f)
            }
            runOnIdle {
                editor.selectLine(2)
                editor.readOnly = true
                editor.toggleExecutingLine()
                markers.value = GCodeLineDecorations(executingLine = 60)
            }
            assertCentered(60)
            runOnIdle {
                assertEquals(2, editor.selectedLine)
                follow.action!!.invoke()
                markers.value = GCodeLineDecorations(executingLine = 90)
            }
            assertCentered(60)
            runOnIdle { follow.action!!.invoke() }
            assertCentered(90)
            runOnIdle { markers.value = GCodeLineDecorations(executingLine = 120) }
            onNodeWithTag("gcode-line-120").assertIsDisplayed()
            runOnIdle { markers.value = GCodeLineDecorations(executingLine = 1) }
            onNodeWithTag("gcode-line-1").assertIsDisplayed()
        }
    }

    @Test fun `formatting is display only and marker toggles share their actions`() {
        val lines = listOf("G1X10", "(keep   spaces)")
        val markers = mutableStateOf(GCodeLineDecorations(executingLine = 1, sentLine = 1))
        editorTest(lines, { markers.value }) { editor ->
            val executing = onNodeWithTag("gcode-executing-line", useUnmergedTree = true)
            val sent = onNodeWithTag("gcode-sent-line", useUnmergedTree = true)
            val row = onNodeWithTag("gcode-line-1")
            row.assertTextContains("G1 X10").performClick().assertIsSelected()
            onNodeWithTag("gcode-line-2").assertTextContains("(keep   spaces)")
            executing.assertTextEquals("•")
            sent.assertDoesNotExist()
            runOnIdle {
                editor.presentationKeys.getValue(RightSoftKeySlot.R5).action?.invoke()
                editor.toggleExecutingLine()
                assertFalse(editor.softKeys.format.active())
                assertFalse(editor.softKeys.executing.active())
            }
            row.assertTextContains("G1X10")
            executing.assertDoesNotExist()
            sent.assertTextEquals("↳")
            runOnIdle {
                editor.softKeys.sent.action?.invoke()
                assertFalse(editor.softKeys.sent.active())
                assertEquals(lines, editor.source)
                editor.toggleExecutingLine()
                editor.readOnly = true
                markers.value = GCodeLineDecorations(executingLine = 2, sentLine = 1)
            }
            sent.assertDoesNotExist()
            onNode(
                hasTestTag("gcode-executing-line") and hasAnyAncestor(hasTestTag("gcode-line-2")),
                useUnmergedTree = true,
            ).assertTextEquals("•")
            row.assertIsSelected()
        }
    }

    @Test fun `loading starts at the top and navigation and append scroll on demand`() = editorTest(
        initialSource = List(40) { "X$it" },
    ) { editor ->
        onNodeWithTag("gcode-line-1").assertIsDisplayed()
        runOnIdle { editor.previousLine() }
        onNodeWithTag("gcode-line-40").assertIsDisplayed().assertIsSelected()
        onNodeWithTag("gcode-buffer").performScrollToIndex(0)
        onNodeWithTag("gcode-line-1").performClick()
        onNodeWithTag("gcode-line-1").assertIsDisplayed().assertIsSelected()
        val input = onNodeWithTag("gcode-input").assertIsFocused()
        onNodeWithTag("other-input").performClick().assertIsFocused()
        onNodeWithTag("keypad-CODE-2").performMouseInput { click() }
        input.assertIsFocused().assert(
            SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString("X0G")),
        )
        input.performKeyInput { pressKey(Key.Enter) }
        onNodeWithTag("gcode-line-1").assertIsDisplayed().assertIsNotSelected()
        onNodeWithTag("gcode-buffer").performScrollToIndex(20)

        runOnIdle { editor.replaceSource(List(40) { "Y$it" }) }
        onNodeWithTag("gcode-line-1").assertIsDisplayed().assertTextContains("Y0")
        input.performTextInput("M2")
        input.performKeyInput { pressKey(Key.Enter) }
        onNodeWithTag("gcode-line-41").assertIsDisplayed().assertTextContains("M2")
    }

    @Test fun `switching editor instances retains independent viewports selections drafts and carets`() = runComposeUiTest {
        val first = GCodeEditor(List(60) { "X$it" })
        val second = GCodeEditor(List(60) { "Y$it" })
        val active = mutableStateOf<GCodeEditor?>(first)
        setContent {
            MaterialTheme {
                active.value?.Render(Modifier.requiredSize(400.dp, 300.dp))
            }
        }
        val input = onNodeWithTag("gcode-input")
        val buffer = onNodeWithTag("gcode-buffer")

        buffer.performScrollToIndex(11)
        onNodeWithTag("gcode-line-12").performClick()
        input.performTextReplacement("G1 X12")
        input.performKeyInput { pressKey(Key.Home); pressKey(Key.DirectionRight) }
        buffer.performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, 9f) }
        runOnIdle {
            assertEquals(11, first.listState.firstVisibleItemIndex)
            assertEquals(9, first.listState.firstVisibleItemScrollOffset)
            active.value = second
        }

        onNodeWithTag("gcode-line-1").assertIsDisplayed()
        buffer.performScrollToIndex(31)
        onNodeWithTag("gcode-line-32").performClick()
        input.performTextReplacement("G0 Y32")
        input.performKeyInput { pressKey(Key.MoveEnd); pressKey(Key.DirectionLeft) }
        buffer.performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, 15f) }
        runOnIdle {
            assertEquals(31, second.listState.firstVisibleItemIndex)
            assertEquals(15, second.listState.firstVisibleItemScrollOffset)
            active.value = first
        }

        onNodeWithTag("gcode-line-12").assertIsDisplayed().assertIsSelected()
        input.assert(SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString("G1 X12")))
        input.assert(SemanticsMatcher.expectValue(SemanticsProperties.TextSelectionRange, TextRange(1)))
        runOnIdle {
            assertEquals(11, first.listState.firstVisibleItemIndex)
            assertEquals(9, first.listState.firstVisibleItemScrollOffset)
            active.value = null
        }
        buffer.assertDoesNotExist()
        runOnIdle { active.value = second }

        onNodeWithTag("gcode-line-32").assertIsDisplayed().assertIsSelected()
        input.assert(SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString("G0 Y32")))
        input.assert(SemanticsMatcher.expectValue(SemanticsProperties.TextSelectionRange, TextRange(5)))
        runOnIdle {
            assertEquals(31, second.listState.firstVisibleItemIndex)
            assertEquals(15, second.listState.firstVisibleItemScrollOffset)
        }
    }

    @Test fun `large source stays immutable and renders edits and status lazily`() {
        val rowCount = 100_000
        val decorations = mutableStateOf(GCodeLineDecorations())
        editorTest(decorations = { decorations.value }) { editor ->
            val loaded = MutableList(rowCount) { "G0 X${it + 1}" }
            val start = TimeSource.Monotonic.markNow()
            val original = runOnIdle {
                editor.replaceSource(loaded)
                loaded[0] = "M2"
                editor.source
            }
            assertFalse(original is MutableList<*>)
            assertEquals(rowCount, original.size)
            onNodeWithTag("gcode-line-1").assertIsDisplayed().assertTextContains("G0 X1")
            onNodeWithTag("gcode-line-$rowCount").assertDoesNotExist()

            val visible = start.elapsedNow()
            highlightedLine(1)
            val indexed = start.elapsedNow()
            val jump = TimeSource.Monotonic.markNow()
            runOnIdle { decorations.value = GCodeLineDecorations(sentLine = 1) }
            onNodeWithTag("gcode-sent-line", useUnmergedTree = true).assertExists()
            runOnIdle {
                assertSame(original, editor.source)
                editor.previousLine()
            }

            val row = onNodeWithTag("gcode-line-$rowCount")
            val input = onNodeWithTag("gcode-input")
            row.assertIsDisplayed().assertIsSelected()
            highlightedLine(rowCount)
            val jumped = jump.elapsedNow()
            input.performKeyInput { pressKey(Key.Enter) }
            runOnIdle {
                assertSame(original, editor.source)
                editor.previousLine()
            }

            input.performTextReplacement("G1 X25")
            runOnIdle { assertSame(original, editor.source) }
            val edit = TimeSource.Monotonic.markNow()
            input.performKeyInput { pressKey(Key.Enter) }
            assertEquals("G1 X25", highlightedLine(rowCount).text)
            System.err.println("100k rows: visible=$visible indexed=$indexed status+jump=$jumped edit=${edit.elapsedNow()}")
            row.assertTextContains("G1 X25")
            val edited = runOnIdle { editor.source }
            assertNotSame(original, edited)
            assertEquals("G0 X$rowCount", original[rowCount - 1])
            assertEquals("G1 X25", edited[rowCount - 1])

            input.performTextInput("M2")
            input.performKeyInput { pressKey(Key.Enter) }
            onNodeWithTag("gcode-line-${rowCount + 1}").assertIsDisplayed().assertTextContains("M2")
            runOnIdle {
                assertEquals(rowCount, edited.size)
                assertEquals(rowCount + 1, editor.source.size)
                editor.replaceSource(edited)
                assertSame(edited, editor.source)
            }
            onNodeWithTag("gcode-line-1").assertIsDisplayed()
        }
    }

    @Test fun `navigation repeats while insert and presentation are single press actions`() {
        val editor = GCodeEditor()
        val previous = editor.softKeys.previousLine
        val next = editor.softKeys.nextLine
        assertSame(previous, editor.rightKeys.getValue(RightSoftKeySlot.R4))
        assertSame(next, editor.rightKeys.getValue(RightSoftKeySlot.R5))
        val insert = editor.rightKeys.getValue(RightSoftKeySlot.R6)
        assertFalse(insert.enabled())
        assertFalse(insert.repeatable)
        assertTrue(previous.repeatable && next.repeatable)
        assertTrue(editor.presentationKeys.values.all { it.active() && !it.repeatable })
        assertFalse(previous.enabled())
        assertFalse(next.enabled())
        editor.replaceSource(listOf("G90", "M2"))
        editor.readOnly = true
        assertTrue(previous.enabled())
        previous.action?.invoke()
        assertEquals(2, editor.selectedLine)
        assertFalse(insert.enabled())
        editor.insertAbove()
        assertEquals(listOf("G90", "M2"), editor.source)
        editor.readOnly = false
        assertTrue(insert.enabled())
        insert.action?.invoke()
        assertEquals(listOf("G90", "", "M2"), editor.source)
        assertEquals(2, editor.selectedLine)
        assertEquals("", editor.input.text)
        editor.previousLine()
        assertEquals(1, editor.selectedLine)
        assertFalse(previous.enabled())
        assertTrue(next.enabled())
        next.action?.invoke()
        editor.nextLine()
        editor.nextLine()
        assertNull(editor.selectedLine)
        assertFalse(next.enabled())
    }
}
