package no.grblcommander.desktop.ui.components.controls.editor

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.runComposeUiTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class EditorSyntaxTest {
    @Test fun `format maps compact ranges and filename changes invalidate styles only`() = runComposeUiTest {
        val editor = GCodeEditor(listOf("  G1X10  Y2 "))
        val original = editor.source
        val filename = mutableStateOf<String?>(null)
        setContent { editor.Render(filename = filename.value) }
        val formatted = highlightedLine(1)
        assertEquals("G1 X10 Y2", formatted.text)
        val axis = formatted.spanStyles.single { it.start == 3 && it.end == 4 }
        assertNotEquals(axis.item.color, formatted.spanStyles.first().item.color)
        runOnIdle {
            editor.selectLine(1)
            editor.toggleFormat()
        }
        val raw = highlightedLine(1)
        assertEquals(original.single(), raw.text)
        assertEquals(axis.item, raw.spanStyles.single { it.start == 4 && it.end == 5 }.item)
        runOnIdle { filename.value = "notes.txt" }
        val plain = onNodeWithTag("gcode-line-1").fetchSemanticsNode().config[SemanticsProperties.Text].last()
        assertEquals(raw.text, plain.text)
        assertTrue(plain.spanStyles.isEmpty())
        runOnIdle { filename.value = "job.macro" }
        assertEquals(raw, highlightedLine(1))
        runOnIdle {
            assertSame(original, editor.source)
            assertEquals(original.single(), editor.input.text)
        }
    }
}
