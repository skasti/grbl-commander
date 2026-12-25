package no.grblcommander.desktop.ui.syntax

import dev.textmate.grammar.raw.GrammarReader
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlinx.coroutines.runBlocking

class SourceTokenizerTest {
    private val language = GrammarReader.readGrammar(
        """{"scopeName":"source.test","patterns":[{"begin":"<","end":">","name":"comment.block"}]}"""
    )

    private fun tokenizer() = SourceTokenizer(SyntaxDefinitions.bundled.compile(language))

    @Test fun `changing whether begin consumes the newline updates anchored matches`() = runBlocking {
        val grammar = GrammarReader.readGrammar(
            """{"scopeName":"source.test","patterns":[{
                "begin":"<\\n?","end":">","name":"meta.block",
                "patterns":[{"match":"\\Gword","name":"keyword.anchored"}]
            }]}"""
        )
        fun fresh() = SourceTokenizer(SyntaxDefinitions.bundled.compile(grammar))
        val tokenizer = fresh()
        val before = listOf("<x", "word", ">", "tail")
        val after = listOf("<", "word", ">", "tail")
        val original = tokenizer.tokenize(before)
        assertEquals("meta.block", original[1].single().scopes.last())
        val expected = fresh().tokenize(after)
        assertEquals("keyword.anchored", expected[1].single().scopes.last())
        val edited = tokenizer.tokenize(after, LineEdit(before, 0))
        assertEquals(expected[1], edited[1])
        assertSame(original[3], edited[3])
        assertEquals(original[1], tokenizer.tokenize(before, LineEdit(after, 0))[1])
    }

    @Test fun `jump to distant row and propagate context through the closing line`() = runBlocking {
        val tokenizer = tokenizer()
        val source = listOf("<") + List(5000) { "text" } + listOf(">", "tail")
        val original = tokenizer.tokenize(source)
        assertEquals("comment.block", original[5000].single().scopes.last())
        assertSame(original, tokenizer.tokenize(source))
        val edited = tokenizer.tokenize(listOf("") + source.drop(1), LineEdit(source, 0))
        assertEquals("source.test", edited[5000].single().scopes.last())
        assertSame(original[5002], edited[5002])
        assertEquals("comment.block", original[5000].single().scopes.last())
    }

    @Test fun `edits match full scans including changes to first-line state and skipped snapshots`() = runBlocking {
        val tokenizer = tokenizer()
        var index = tokenizer.tokenize(listOf("a", "b", ">", "tail"))
        suspend fun change(at: Int, edit: MutableList<String>.() -> Unit) {
            val before = index.source
            val next = before.toMutableList().apply(edit)
            index = tokenizer.tokenize(next, LineEdit(before, at))
            val expected = tokenizer().tokenize(next)
            assertEquals(expected.rows, index.rows)
        }
        change(1) { add(1, "<") }
        change(0) { removeAt(0) }
        change(0) { add(0, "header") }
        change(1) { removeAt(1) }
        change(1) { set(1, "<") }
        change(4) { add("last") }
        change(4) { removeAt(4) }
        val replacement = listOf("plain", "text")
        assertEquals(tokenizer().tokenize(replacement).rows,
            tokenizer.tokenize(replacement, LineEdit(listOf("<", "text"), 0)).rows)
    }
}
