package no.grblcommander.desktop.ui

import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsPropertyKey
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.withAnnotation

/** Empty ranges mark the whole element; nonempty ranges mark only inline text. */
internal val VolatileContent = SemanticsPropertyKey<List<TextRange>>("VolatileContent") { parent, _ -> parent }
private const val VOLATILE_TEXT = "volatile-content"

/** Marks a value that can vary between otherwise equivalent executions, without changing its rendering. */
internal fun Modifier.volatileContent(): Modifier = semantics { this[VolatileContent] = emptyList() }

/** Keeps stable text in the same element (including selectable console entries). */
internal fun Modifier.volatileContent(text: AnnotatedString): Modifier {
    val ranges = text.getStringAnnotations(VOLATILE_TEXT, 0, text.length)
        .filter { it.start < it.end }
        .map { TextRange(it.start, it.end) }
    return if (ranges.isEmpty()) this else semantics { this[VolatileContent] = ranges }
}

internal fun AnnotatedString.Builder.appendVolatileContent(value: String) =
    withAnnotation(VOLATILE_TEXT, "") { append(value) }
