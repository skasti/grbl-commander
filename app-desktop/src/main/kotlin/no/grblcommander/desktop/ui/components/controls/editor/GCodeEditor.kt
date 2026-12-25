package no.grblcommander.desktop.ui.components.controls.editor

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import kotlinx.collections.immutable.toPersistentList
import no.grblcommander.desktop.ui.components.controls.KeypadAction
import no.grblcommander.desktop.ui.components.controls.editWithKeypad
import no.grblcommander.desktop.ui.navigation.RightSoftKeySlot
import no.grblcommander.desktop.ui.syntax.SourceHighlighting
import no.grblcommander.desktop.ui.syntax.SourceSnapshot
import no.grblcommander.machine.protocol.GrblProtocol

/**
 * Local editor state. [validate] returns an error message for a rejected user edit.
 * By default it checks GRBL line framing. Custom validators can call [validateGrblLine]
 * before applying additional constraints.
 * Caller-supplied source bypasses edit validation and is stored verbatim.
 */
class GCodeEditor(
    initialSource: List<String> = emptyList(),
    private val validate: (String) -> String? = Companion::validateGrblLine,
) {
    // Compare snapshot identities so edits deep in the list skip a full prefix comparison.
    internal var snapshot by mutableStateOf(SourceSnapshot(initialSource.toPersistentList()))
        private set
    internal val highlighting = SourceHighlighting()
    private val lines get() = snapshot.lines

    /** Observable immutable snapshot. Reading it is constant time. */
    val source: List<String> get() = lines

    var readOnly by mutableStateOf(false)
    internal var editingLocked by mutableStateOf(false)
        private set

    internal fun updateAccess(readOnly: Boolean, editingLocked: Boolean) {
        this.readOnly = readOnly || editingLocked
        this.editingLocked = editingLocked
        if (editingLocked) clearSelection()
    }

    var selectedLine by mutableStateOf<Int?>(null)
        private set
    internal data class CopySelection(val anchor: Int, val end: Int = anchor, val failed: Boolean = false) {
        val range get() = minOf(anchor, end)..maxOf(anchor, end)
    }

    internal var selecting by mutableStateOf(false)
        private set
    internal var copySelection by mutableStateOf<CopySelection?>(null)
        private set

    internal var writeClipboard by mutableStateOf<((String) -> Unit)?>(null)

    internal fun copyLines() {
        if (editingLocked) return
        val write = writeClipboard ?: return
        write(selectedSourceText() ?: return)
    }

    internal fun copyFinished(selection: CopySelection, success: Boolean) {
        // A delayed write must not clear or flag a replacement selection.
        if (copySelection !== selection) return
        if (success) clearSelection() else copySelection = selection.copy(failed = true)
    }

    internal fun toggleSelection() {
        if (selecting) clearSelection() else if (!editingLocked && lines.isNotEmpty()) selecting = true
    }

    internal fun clearSelection() {
        selecting = false
        copySelection = null
    }

    internal fun markLine(line: Int, fromEditLine: Boolean = false) {
        if (editingLocked || line !in 1..lines.size) return
        val anchor = copySelection?.anchor ?: selectedLine?.takeIf { fromEditLine } ?: line
        selecting = true
        copySelection = CopySelection(anchor, line)
    }

    internal fun moveEndpoint(delta: Int) {
        if (!selecting) return
        val current = copySelection?.end ?: selectedLine
        val line = if (current == null) listState.firstVisibleItemIndex + 1
            else (current + delta).coerceIn(1, lines.size)
        markLine(line, fromEditLine = true)
        keepContext(line - 1)
    }

    internal fun selectedSourceText(): String? {
        val range = copySelection?.range ?: return null
        return lines.subList(range.first - 1, range.last).joinToString("\n")
    }

    var autoFormat by mutableStateOf(true)
        private set
    var followExecutingLine by mutableStateOf(true)
        private set
    var showExecutingLine by mutableStateOf(true)
        private set
    var showSentLine by mutableStateOf(true)
        private set

    internal val listState = LazyListState()

    internal var input by mutableStateOf(TextFieldValue())
        private set
    internal var error by mutableStateOf<String?>(null)
        private set
    internal var keypadFocusRequest by mutableStateOf(0)
        private set
    private var newLineDraft = TextFieldValue()

    val canSelectPrevious get() = (selectedLine ?: (lines.size + 1)) > 1
    val canSelectNext get() = selectedLine != null

    val softKeys = GCodeEditorSoftKeys(this)
    val rightKeys = mapOf(
        RightSoftKeySlot.R4 to softKeys.previousLine,
        RightSoftKeySlot.R5 to softKeys.nextLine,
        RightSoftKeySlot.R6 to softKeys.insert,
    )
    val presentationKeys = mapOf(
        RightSoftKeySlot.R1 to softKeys.follow,
        RightSoftKeySlot.R5 to softKeys.format,
        RightSoftKeySlot.R6 to softKeys.executing,
        RightSoftKeySlot.R7 to softKeys.sent,
    )

    /** Loads source from the first row and clears the row selection, draft and validation feedback. */
    fun replaceSource(source: List<String>) {
        clearSelection()
        snapshot = SourceSnapshot(source.toPersistentList())
        selectedLine = null
        newLineDraft = TextFieldValue()
        updateDraft(TextFieldValue())
        listState.requestScrollToItem(0)
    }

    /** Selects a one-based source line, or restores the new-line draft when passed null. */
    fun selectLine(lineNumber: Int?) {
        clearSelection()
        if (lineNumber == selectedLine || (lineNumber != null && lineNumber !in 1..lines.size)) return
        if (selectedLine == null) newLineDraft = input
        loadLine(lineNumber)
    }

    private fun loadLine(lineNumber: Int?) {
        selectedLine = lineNumber
        updateDraft(if (lineNumber == null) newLineDraft else {
            val text = lines[lineNumber - 1]
            TextFieldValue(text, TextRange(text.length))
        })
    }

    fun previousLine() {
        if (canSelectPrevious) navigateTo(selectedLine?.minus(1) ?: lines.size)
    }

    fun nextLine() {
        val line = selectedLine ?: return
        navigateTo((line + 1).takeIf { it <= lines.size })
    }

    internal fun firstLine() {
        if (lines.isNotEmpty()) navigateTo(1)
    }

    internal fun lastLine() {
        if (lines.isNotEmpty()) navigateTo(lines.size)
    }

    private fun navigateTo(lineNumber: Int?) {
        selectLine(lineNumber)
        if (lineNumber != null) keepContext(lineNumber - 1)
    }

    private fun keepContext(index: Int) {
        val layout = listState.layoutInfo
        val visible = layout.visibleItemsInfo
        val first = visible.firstOrNull { it.offset >= layout.viewportStartOffset }
        val last = visible.lastOrNull { it.offset + it.size <= layout.viewportEndOffset }
        when {
            first == null || index <= first.index ->
                listState.requestScrollToItem((index - 1).coerceAtLeast(0))
            last == null || index >= last.index -> {
                // Anchor the row after the margin just outside the viewport.
                // LazyColumn fills backwards using the actual heights of wrapped rows.
                if (index + 2 < lines.size) listState.requestScrollToItem(index + 2, -layout.viewportSize.height)
                else listState.requestScrollToItem(lines.lastIndex)
            }
        }
    }

    internal fun deleteEmptyLine(): Boolean {
        val line = selectedLine ?: return false
        if (readOnly || input.text.isNotEmpty()) return false
        clearSelection()
        snapshot = snapshot.changed(line - 1, lines.builder().apply { removeAt(line - 1) }.build())
        val next = if (lines.isEmpty()) null else (line - 1).coerceAtLeast(1)
        // Deleting the first row changes its contents without changing its number.
        loadLine(next)
        if (next != null) keepContext(next - 1)
        return true
    }

    fun insertAbove() {
        val index = selectedLine?.minus(1) ?: return
        if (readOnly) return
        clearSelection()
        snapshot = snapshot.changed(index, lines.addingAt(index, ""))
        updateDraft(TextFieldValue())
        listState.requestScrollToItem(index)
        keypadFocusRequest++
    }

    fun toggleFollowExecutingLine() { followExecutingLine = !followExecutingLine }
    fun toggleFormat() { autoFormat = !autoFormat }
    fun toggleExecutingLine() { showExecutingLine = !showExecutingLine }
    fun toggleSentLine() { showSentLine = !showSentLine }

    fun onKeypadAction(action: KeypadAction) {
        if (readOnly) return
        if (action != KeypadAction.Backspace || !deleteEmptyLine()) {
            editWithKeypad(input, action, ::edit, ::commit)
        }
        keypadFocusRequest++
    }

    internal fun edit(value: TextFieldValue) {
        if (readOnly) return
        if (value.text != input.text) clearSelection()
        updateDraft(value)
    }

    internal fun commit() {
        if (readOnly) return
        clearSelection()
        val text = input.text
        error = validate(text)
        if (error != null) return

        val line = selectedLine
        if (line == null) {
            snapshot = snapshot.changed(lines.size, lines.adding(text))
            updateDraft(TextFieldValue())
            listState.requestScrollToItem(lines.lastIndex)
        } else {
            val index = line - 1
            if (lines[index] != text) snapshot = snapshot.changed(index, lines.replacingAt(index, text))
            if (text.isEmpty()) nextLine() else selectLine(null)
        }
    }

    private fun updateDraft(value: TextFieldValue) {
        input = value
        error = null
    }

    companion object {
        fun validateGrblLine(line: String): String? = GrblProtocol.commandValidationError(line)
    }
}
