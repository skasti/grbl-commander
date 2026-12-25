package no.grblcommander.desktop.ui.syntax

import kotlinx.collections.immutable.PersistentList

/** Identity keeps composition keys independent of list contents. */
internal class SourceSnapshot(val lines: PersistentList<String>, val edit: LineEdit? = null) {
    fun changed(index: Int, updated: PersistentList<String>) = SourceSnapshot(updated, LineEdit(lines, index))
}
