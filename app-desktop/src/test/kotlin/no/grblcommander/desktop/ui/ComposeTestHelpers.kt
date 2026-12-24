package no.grblcommander.desktop.ui

import androidx.compose.ui.test.*

@OptIn(ExperimentalTestApi::class)
internal fun ComposeUiTest.awaitTag(tag: String) {
    waitUntil(timeoutMillis = 5_000) { onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
}

@OptIn(ExperimentalTestApi::class)
internal fun ComposeUiTest.awaitText(text: String, substring: Boolean = false) {
    waitUntil(timeoutMillis = 5_000) { onAllNodesWithText(text, substring = substring).fetchSemanticsNodes().isNotEmpty() }
}
