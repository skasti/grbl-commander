package no.grblcommander.desktop.ui.components.controls.editor

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.text.AnnotatedString
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalTestApi::class)
internal fun ComposeUiTest.highlightedLine(number: Int): AnnotatedString {
    val row = onNodeWithTag("gcode-line-$number")
    fun text() = row.fetchSemanticsNode().config[SemanticsProperties.Text].last()
    waitUntil(timeoutMillis = 30.seconds.inWholeMilliseconds) { text().spanStyles.isNotEmpty() }
    return text()
}
