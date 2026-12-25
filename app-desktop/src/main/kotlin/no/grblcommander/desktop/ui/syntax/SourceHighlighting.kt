package no.grblcommander.desktop.ui.syntax

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import dev.textmate.grammar.raw.RawGrammar
import kotlinx.coroutines.CancellationException

internal val LocalSyntax = staticCompositionLocalOf { SyntaxDefinitions.bundled }

/** Retained with the document, including while its view is absent. */
internal class SourceHighlighting {
    private var language: RawGrammar? = null
    private var tokenizer: SourceTokenizer? = null
    private var index by mutableStateOf<TokenIndex?>(null)

    @Composable
    fun current(snapshot: SourceSnapshot, filename: String?): TokenIndex? {
        val definitions = LocalSyntax.current
        val selected = definitions.language(filename)
        LaunchedEffect(snapshot, selected) {
            if (language != selected) {
                index = null
                tokenizer = selected?.let { SourceTokenizer(definitions.compile(it)) }
                language = selected
            }
            val worker = tokenizer ?: return@LaunchedEffect
            try {
                index = worker.tokenize(snapshot.lines, snapshot.edit)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                System.err.println("Could not highlight source ($failure)")
                index = null
            } catch (_: StackOverflowError) {
                // A recursive custom grammar can exceed the JVM stack.
                index = null
            }
        }
        return index?.takeIf { language == selected && it.source === snapshot.lines }
    }
}
