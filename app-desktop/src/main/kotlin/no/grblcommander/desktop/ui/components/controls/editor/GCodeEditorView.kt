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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import no.grblcommander.desktop.ui.layout.ShellColors

/** One-based source positions resolved by the caller. */
data class GCodeLineDecorations(val executingLine: Int? = null, val sentLine: Int? = null)

private val executionBackground = Color(0xFF20372A)
private val executionMarker = Color(0xFF93D6A3)
private val sentMarker = Color(0xFF8BD7FF)

private val numericWord = Regex("""[A-Za-z][+-]?(?:[0-9]+(?:\.[0-9]*)?|\.[0-9]+)""")
private val numericBlock = Regex(""" *(?:${numericWord.pattern} *)+""")

private fun formatLine(line: String): String =
    if (numericBlock.matches(line)) numericWord.findAll(line).joinToString(" ") { it.value } else line

private fun GCodeEditor.handleNavigation(event: KeyEvent): Boolean {
    if (event.isShiftPressed || event.isAltPressed || event.isMetaPressed) return false
    val action = when {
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
) = key(this) {
    val focus = remember { FocusRequester() }
    val lines = source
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
                    .pointerInput(this@Render) { detectTapGestures { selectLine(null) } },
                state = listState,
            ) {
                items(lines.size) { index ->
                    val lineNumber = index + 1
                    val editing = selected == lineNumber
                    val executing = showExecutingLine && decorations.executingLine == lineNumber
                    val sent = showSentLine && decorations.sentLine == lineNumber
                    val background = when {
                        editing -> MaterialTheme.colorScheme.secondaryContainer
                        executing -> executionBackground
                        else -> Color.Transparent
                    }
                    Row(
                        Modifier.fillMaxWidth()
                            .selectable(selected = editing) {
                                selectLine(if (editing) null else lineNumber)
                                focus.requestFocus()
                            }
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
                            if (autoFormat) formatLine(line) else line,
                            Modifier.weight(1f).padding(start = 1.dp).background(background).padding(inset),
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
        if (!editable) {
            LaunchedEffect(Unit) {
                withFrameNanos { }
                focus.requestFocus()
            }
        } else {
            LaunchedEffect(selected, lines.size, keypadFocusRequest) {
                // Let the text field lay out its updated draft before starting a focus session.
                withFrameNanos { }
                focus.requestFocus()
            }
            OutlinedTextField(
                value = input,
                onValueChange = ::edit,
                singleLine = true,
                label = { Text(selected?.let { "Edit line $it" } ?: "New line") },
                isError = error != null,
                supportingText = error?.let { message -> { Text(message) } },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { commit() }),
                modifier = Modifier.fillMaxWidth().testTag("gcode-input").focusRequester(focus)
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
