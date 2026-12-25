package no.grblcommander.desktop.ui.syntax

import dev.textmate.grammar.Grammar
import dev.textmate.grammar.Token
import dev.textmate.grammar.TokenizeLineResult
import kotlinx.collections.immutable.PersistentList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** One committed row change. The old snapshot identifies which index the edit applies to. */
internal class LineEdit(val before: List<String>, val index: Int)

internal class TokenIndex(
    val source: List<String>,
    internal val rows: PersistentList<TokenizeLineResult>,
) {
    operator fun get(index: Int): List<Token> = rows[index].tokens
}

/** One per document and grammar. Only publish complete indexes, even across cancellation. */
internal class SourceTokenizer(private val grammar: Grammar) {
    private val lock = Mutex()
    private var cached: TokenIndex? = null

    suspend fun tokenize(source: List<String>, edit: LineEdit? = null): TokenIndex = withContext(Dispatchers.Default) {
        lock.withLock {
            val previous = cached
            if (previous?.source === source) return@withLock previous
            val incremental = edit != null && previous != null && edit.before === previous.source
            val start = if (incremental) edit.index else 0
            val old = if (incremental) previous.rows else persistentListOf()
            val rows = old.builder()
            val delta = source.size - old.size
            if (incremental && delta < 0) rows.removeAt(start)
            var state = old.getOrNull(start - 1)?.ruleStack
            for (index in start until source.size) {
                ensureActive()
                // The suffix is unchanged. Reuse it once its incoming grammar state matches.
                if (incremental && (index > start || delta < 0) &&
                    state == old.getOrNull(index - delta - 1)?.ruleStack
                ) break
                val line = grammar.tokenizeLine(source[index], state)
                if (index == rows.size || (index == start && delta > 0)) rows.add(index, line)
                else rows[index] = line
                state = line.ruleStack
            }
            TokenIndex(source, rows.build()).also { cached = it }
        }
    }
}
