package no.grblcommander.desktop.ui.components.controls.editor

import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isShiftPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import no.grblcommander.desktop.ui.layout.ShellColors
import no.grblcommander.desktop.ui.syntax.LocalSyntax
import java.awt.datatransfer.StringSelection

/** One-based source positions resolved by the caller. */
data class GCodeLineDecorations(val executingLine: Int? = null, val sentLine: Int? = null)

private val copyBackground = Color(0xFF40304D)
private val copyStripe = Color(0xFFE0A4FF)
private val executionBackground = Color(0xFF20372A)
private val executionMarker = Color(0xFF93D6A3)
private val sentMarker = Color(0xFF8BD7FF)

private fun GCodeEditor.handleNavigation(event: KeyEvent): Boolean {
    if (event.isAltPressed || event.isMetaPressed) return false
    val extend = selecting && event.isShiftPressed && !event.isCtrlPressed
    val action: () -> Unit = when {
        extend && event.key == Key.DirectionUp -> ({ moveEndpoint(-1) })
        extend && event.key == Key.DirectionDown -> ({ moveEndpoint(1) })
        event.isShiftPressed -> return false
        selecting && !event.isCtrlPressed && event.key == Key.Escape -> ::clearSelection
        event.isCtrlPressed && event.key == Key.C && copySelection != null &&
            (readOnly || input.selection.collapsed) -> ::copyLines
        !event.isCtrlPressed && event.key == Key.DirectionUp -> ::previousLine
        !event.isCtrlPressed && event.key == Key.DirectionDown -> ::nextLine
        event.isCtrlPressed && (event.key == Key.Home || event.key == Key.MoveHome) -> ::firstLine
        event.isCtrlPressed && event.key == Key.MoveEnd -> ::lastLine
        else -> return false
    }
    if (event.type == KeyEventType.KeyDown) action()
    return true
}

@Composable
fun GCodeEditor.Render(
    modifier: Modifier = Modifier,
    decorations: GCodeLineDecorations = GCodeLineDecorations(),
    filename: String? = null,
) = key(this) {
    val focus = remember { FocusRequester() }
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    DisposableEffect(clipboard, scope) {
        writeClipboard = { text ->
            val selection = checkNotNull(copySelection)
            scope.launch {
                try {
                    clipboard.setClipEntry(ClipEntry(StringSelection(text)))
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    copyFinished(selection, success = false)
                    return@launch
                }
                copyFinished(selection, success = true)
            }
        }
        onDispose { writeClipboard = null }
    }
    val range = copySelection?.range
    var shiftClick by remember { mutableStateOf(false) }
    val lines = source
    val tokens = highlighting.current(snapshot, filename)
    val theme = LocalSyntax.current.theme
    val selected = selectedLine
    val editable = !readOnly

    val shape = RoundedCornerShape(6.dp)
    val codeStyle = LocalTextStyle.current.copy(fontFamily = FontFamily.Monospace)
    val digits = lines.size.toString().length.coerceAtLeast(2)
    val numberPixels = rememberTextMeasurer().measure("0".repeat(digits), codeStyle).size.width
    val numberWidth = with(LocalDensity.current) { numberPixels.toDp() }
    val markerWidth = 16.dp
    val inset = 8.dp
    val gutterWidth = numberWidth + markerWidth * 2 + inset

    val target = decorations.executingLine?.takeIf { followExecutingLine && it in 1..lines.size }
    if (target != null) {
        LaunchedEffect(target, autoFormat) {
            val index = target - 1
            snapshotFlow { listState.layoutInfo.viewportSize }.collect { viewport ->
                if (viewport.height == 0) return@collect
                // Bring distant rows into layout first so wrapped lines use their measured height.
                fun row() = listState.layoutInfo.visibleItemsInfo.firstOrNull { it.index == index }
                if (row() == null) listState.scrollToItem(index, -viewport.height / 2)
                val item = row() ?: return@collect
                listState.requestScrollToItem(index, (item.size - viewport.height) / 2)
            }
        }
    }

    Column(modifier.onPreviewKeyEvent(::handleNavigation), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            Modifier.weight(1f).fillMaxWidth().clip(shape)
                .background(ShellColors.header).border(1.dp, ShellColors.outline, shape),
        ) {
            LazyColumn(
                modifier = Modifier.weight(1f).fillMaxHeight().testTag("gcode-buffer")
                    .background(ShellColors.frame)
                    .drawBehind {
                        val width = gutterWidth.roundToPx().toFloat()
                        drawRect(ShellColors.header, size = Size(width, size.height))
                        drawRect(ShellColors.outline, Offset(width, 0f), Size(1.dp.toPx(), size.height))
                    }
                    .then(if (editable) Modifier else Modifier.focusRequester(focus).focusable())
                    .pointerInput(this@Render) {
                        awaitPointerEventScope {
                            while (true) {
                                val event = awaitPointerEvent(PointerEventPass.Initial)
                                if (event.type == PointerEventType.Press) shiftClick = event.keyboardModifiers.isShiftPressed
                            }
                        }
                    }
                    .pointerInput(this@Render) {
                        detectTapGestures { if (selecting) clearSelection() else selectLine(null) }
                    },
                state = listState,
            ) {
                items(lines.size) { index ->
                    val lineNumber = index + 1
                    val editing = selected == lineNumber
                    val marked = range != null && lineNumber in range
                    val executing = showExecutingLine && decorations.executingLine == lineNumber
                    val sent = showSentLine && decorations.sentLine == lineNumber
                    val background = when {
                        editing -> MaterialTheme.colorScheme.secondaryContainer
                        executing -> executionBackground
                        marked -> copyBackground
                        else -> Color.Transparent
                    }
                    Row(
                        Modifier.fillMaxWidth()
                            .selectable(selected = editing) {
                                if (selecting || (shiftClick && selectedLine != null)) {
                                    markLine(lineNumber, fromEditLine = shiftClick)
                                } else selectLine(if (editing) null else lineNumber)
                                focus.requestFocus()
                            }
                            .semantics { if (marked) stateDescription = "Selected for copy" }
                            .testTag("gcode-line-$lineNumber"),
                    ) {
                        Row(Modifier.width(gutterWidth).padding(start = inset, top = inset, bottom = inset)) {
                            Text(
                                lineNumber.toString(), Modifier.weight(1f), style = codeStyle,
                                color = ShellColors.muted, textAlign = TextAlign.End, softWrap = false,
                            )
                            // Reserve the first marker column for future breakpoint markers.
                            Spacer(Modifier.width(markerWidth))
                            Box(Modifier.width(markerWidth)) {
                                when {
                                    executing -> Text("•", Modifier.testTag("gcode-executing-line"),
                                        color = executionMarker, style = codeStyle)
                                    sent -> Text("↳", Modifier.testTag("gcode-sent-line"),
                                        color = sentMarker, style = codeStyle)
                                }
                            }
                        }
                        val line = lines[index]
                        Text(
                            displayLine(line, autoFormat, tokens?.get(index), theme),
                            Modifier.weight(1f).padding(start = 1.dp).background(background)
                                .drawBehind {
                                    if (marked) drawRect(copyStripe, size = Size(3.dp.toPx(), size.height))
                                }.padding(inset),
                            style = codeStyle, color = ShellColors.text,
                        )
                    }
                }
            }
            if (listState.canScrollBackward || listState.canScrollForward) {
                VerticalScrollbar(
                    adapter = rememberScrollbarAdapter(listState),
                    modifier = Modifier.fillMaxHeight().testTag("gcode-scrollbar"),
                    style = LocalScrollbarStyle.current.copy(
                        thickness = 20.dp,
                        minimalHeight = 40.dp,
                        unhoverColor = ShellColors.text.copy(alpha = 0.45f),
                        hoverColor = ShellColors.text.copy(alpha = 0.75f),
                    ),
                )
            }
        }
        if (copySelection?.failed == true) {
            Text("Could not copy to clipboard. Try again.", color = MaterialTheme.colorScheme.error)
        }
        if (!editable) {
            LaunchedEffect(selecting) {
                withFrameNanos { }
                focus.requestFocus()
            }
        } else {
            LaunchedEffect(selected, lines.size, keypadFocusRequest, selecting) {
                // Let the text field lay out its updated draft before starting a focus session.
                withFrameNanos { }
                focus.requestFocus()
            }
            val draft = input
            OutlinedTextField(
                value = draft,
                onValueChange = ::edit,
                singleLine = true,
                label = { Text(selected?.let { "Edit line $it" } ?: "New line") },
                isError = error != null,
                supportingText = error?.let { message -> { Text(message) } },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { commit() }),
                modifier = Modifier.fillMaxWidth().testTag("gcode-input").focusRequester(focus)
                    .onFocusChanged { focusState ->
                        // Compose collapses the selection when a row or softkey takes focus.
                        if (!focusState.isFocused && !draft.selection.collapsed && input.selection.collapsed &&
                            selectedLine == selected && input.text == draft.text
                        ) edit(draft)
                    }
                    .onPreviewKeyEvent { event ->
                        if (event.key == Key.Backspace) {
                            return@onPreviewKeyEvent event.type == KeyEventType.KeyDown && deleteEmptyLine()
                        }
                        if (event.key != Key.Enter && event.key != Key.NumPadEnter) false
                        else {
                            if (event.type == KeyEventType.KeyUp) commit()
                            true
                        }
                    },
            )
        }
    }
}
