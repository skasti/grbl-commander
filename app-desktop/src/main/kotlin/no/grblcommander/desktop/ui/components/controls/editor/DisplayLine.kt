package no.grblcommander.desktop.ui.components.controls.editor

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import dev.textmate.grammar.Token
import dev.textmate.theme.FontStyle as TextMateStyle
import dev.textmate.theme.Theme

private val numericWord = Regex("""[A-Za-z][+-]?(?:[0-9]+(?:\.[0-9]*)?|\.[0-9]+)""")
private val numericBlock = Regex(""" *(?:${numericWord.pattern} *)+""")

internal fun displayLine(line: String, format: Boolean, tokens: List<Token>?, theme: Theme): AnnotatedString {
    val styled = buildAnnotatedString {
        append(line)
        for (token in tokens.orEmpty()) {
            // The tokenizer adds a synthetic newline to each source line.
            val end = token.endIndex.coerceAtMost(line.length)
            if (token.startIndex >= end) continue
            val style = theme.match(token.scopes)
            val flags = style.fontStyle
            val decoration = when {
                TextMateStyle.UNDERLINE in flags && TextMateStyle.STRIKETHROUGH in flags ->
                    TextDecoration.Underline + TextDecoration.LineThrough
                TextMateStyle.UNDERLINE in flags -> TextDecoration.Underline
                TextMateStyle.STRIKETHROUGH in flags -> TextDecoration.LineThrough
                else -> null
            }
            addStyle(
                SpanStyle(
                    color = Color(style.foreground),
                    fontWeight = if (TextMateStyle.BOLD in flags) FontWeight.Bold else null,
                    fontStyle = if (TextMateStyle.ITALIC in flags) FontStyle.Italic else null,
                    textDecoration = decoration,
                ),
                token.startIndex, end,
            )
        }
    }
    if (!format || !numericBlock.matches(line)) return styled
    return buildAnnotatedString {
        for (word in numericWord.findAll(line)) {
            if (length > 0) append(' ')
            append(styled.subSequence(word.range.first, word.range.last + 1))
        }
    }
}
