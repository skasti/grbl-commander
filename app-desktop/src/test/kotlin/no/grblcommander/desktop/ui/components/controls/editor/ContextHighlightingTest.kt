package no.grblcommander.desktop.ui.components.controls.editor

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.text.input.TextFieldValue
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import no.grblcommander.configuration.ConfigurationDirectory
import no.grblcommander.desktop.ui.syntax.LocalSyntax
import no.grblcommander.desktop.ui.syntax.SyntaxDefinitions
import org.junit.jupiter.api.io.TempDir

@OptIn(ExperimentalTestApi::class)
class ContextHighlightingTest {
    @TempDir lateinit var root: Path

    @Test fun `jump and recolor multiline context then close it with an earlier edit`() = runComposeUiTest {
        val directory = ConfigurationDirectory("syntax", root)
        directory.file("block.tmLanguage.json").createIfMissing(
            """{"scopeName":"source.block","fileTypes":["block"],
                "patterns":[{"name":"comment.block","begin":"<","end":">"}]}"""
        )
        val definitions = mutableStateOf(SyntaxDefinitions.load(directory))
        val editor = GCodeEditor(listOf("<") + List(1_000) { "content" })
        setContent {
            CompositionLocalProvider(LocalSyntax provides definitions.value) {
                editor.Render(filename = "example.block")
            }
        }
        val buffer = onNodeWithTag("gcode-buffer")
        val first = highlightedLine(1).spanStyles.first().item.color
        buffer.performScrollToIndex(1000)
        fun lastColor() = highlightedLine(1001).spanStyles.single().item.color
        assertEquals(first, lastColor())
        directory.file("test.tmTheme.json").createIfMissing(
            """{"tokenColors":[{"scope":"comment","settings":{"foreground":"#EE77DD"}}]}"""
        )
        runOnIdle { definitions.value = SyntaxDefinitions.load(directory) }
        assertEquals(Color(0xFFEE77DD), lastColor())
        runOnIdle {
            editor.selectLine(1)
            editor.edit(TextFieldValue("G0"))
            editor.commit()
        }
        assertNotEquals(Color(0xFFEE77DD), lastColor())
    }
}
