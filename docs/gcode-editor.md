# G-code editor control

The owner retains a `ui.components.controls.editor.GCodeEditor` instance for
source, viewport position, editing actions and softkeys. The Compose extension
`editor.Render(...)` displays the numbered source list within the owner's
workspace and adds a single-line input when editing. Row numbers start at one
and are independent of G-code `N` words.

Program and MDI use the same framed source panel in both editing and read-only
views. The lighter gutter spans the viewport, with a continuous divider beside
the source. When the source exceeds the viewport height, a vertical scrollbar
appears at the right edge of the source panel. Dragging it scrolls the same list as touch
and mouse-wheel input, preserving the selection, draft, markers and Follow
setting. Right-aligned row numbers have space for at least two
digits and enough for the total row count. The marker columns sit between the
numbers and the divider. Numbers and markers align with the first visual
line of each row. Wrapped text stays in the source column, where selection
and execution backgrounds cover the full row height.

## Source and input

Initialize the state with source lines or call `replaceSource(lines)` to load a
different source. Both operations preserve each line verbatim, including blank
lines and blocks that the caller's edit validator might reject. Reading
`source` returns the current immutable snapshot in constant time and registers
a Compose state read. A retained snapshot keeps its original contents after an
edit. The persistent list supports indexed reads and shares storage between
versions on append and single-line replacement. Initializing or replacing
source converts an ordinary list in one pass and reuses an existing persistent
snapshot. The lazy view indexes and formats rows as they are composed.

Replacing source clears the row selection, drafts and validation feedback and
preserves the display toggles
and read-only setting. The viewport starts at the first row when source is
initialized or replaced.
Each editor retains its scroll position, selection, draft and caret while its
view is absent. An owner can switch between editor instances at the same
rendering site by retaining one instance per source.

Enter appends the new-line draft or replaces the selected row. With empty
input this adds a blank row or clears the selected row in place. Clearing a
row selects the next row for editing when one exists. Clearing the last row
restores the unfinished new-line draft.

Physical and keypad Backspace delete a selected row only when its input is
already empty. Removing the last character leaves the row in place until
another Backspace. Deletion selects the preceding row, or the new first row
when deleting the first. Removing the only row restores the new-line draft.
Backspace on an empty new-line draft has no effect.

The default
validator checks [GRBL line framing](grbl-session.md#protocol-framing). A caller
can supply a `validate` callback to replace that policy, or call
`GCodeEditor.validateGrblLine(line)` from the callback and check additional
rules when it returns null. A validation message appears under the input and
the draft stays available for correction. Selecting a row loads its source
into the input with the caret at the end. Selecting it again, tapping
empty list space, moving past the last row, or saving a nonempty replacement returns to
the unfinished new-line draft and restores its caret or selection. Browsing
another row discards an unsaved replacement. Selecting a row focuses the input when
editing. Tapping a row or returning to the new-line draft leaves the scroll
position unchanged. Appending a row brings it into view.

With focus in the editor, Up and Down perform the same actions as R4 and R5
in both editable and read-only mode. Ctrl+Home and Ctrl+End select the first
and last source rows respectively. An empty buffer has no row to select.
Unmodified Home and End retain their text editing behavior.

R4 and R5 keep the viewport still while the selected row has a fully visible
row on either side. At an edge, navigation scrolls just enough to show one
row of context above or below the selection when possible. Clearing and
deleting rows use the same rule for the resulting selection.

An owner wires independently placed [keypad clusters](keypads.md#editing-and-input)
to `editor::onKeypadAction`. Keypad input returns focus to the text field
when editing. Physical Enter, numpad Enter and keypad Enter use the same
commit action.
`readOnly` hides the input and gives its space to the source list. Keypad edits
and commits are blocked. Selection, navigation, scrolling, formatting, line
markers and caller-driven source updates remain available. Changing `readOnly`
preserves the current draft, caret and selected row. Returning to editing
shows and focuses the input with its retained draft and caret.

## Copying source lines

The [owning editor's execution lock](programs-macros-tools.md#editor-execution)
clears any copy range and blocks all ways of selecting or copying source
ranges. Read-only mode alone permits copying. With the lock active, Shift+click
behaves like an ordinary single-row click.

In Program and MDI, press **F8 Edit tools**, then **F1 Select lines**.
Tap the first and last source rows in either order. Another tap moves the
endpoint. Scroll between taps to select beyond the viewport. A single tap
selects one row. With an edit row selected, Shift+click opens Edit tools
and extends from that row.

With editor focus in selection mode, Shift+Up and Shift+Down move the endpoint.
Before the first tap they extend from the selected row or start at the first
visible row. **F2 Copy** shows the selected row count. Press it to copy the
range. Ctrl+C does the same with editor focus unless the input has selected
text, which takes priority.

A successful clipboard write clears the copied range. If the write fails,
the editor displays an error and keeps the range selected. Press F2 to retry.
F1, Escape or tapping empty list space cancels selection.
Copying or cancelling keeps Edit tools open. Press F8 to return to the
machine controls and clear any remaining copy selection.
Ordinary row navigation and source edits end selection and retain their
single-line behavior. Loading another source clears the range.

A purple stripe marks every included row, including wrapped and empty rows.
The edit background retains priority. Selection leaves the input
draft, caret, edit target, Follow and execution markers intact. Switching
read-only mode preserves the range. Copy reads committed source in file
order with a line feed between rows, preserving whitespace and comments.
Line numbers, markers, syntax styling and Format spacing stay out of the
clipboard.

## Actions and default softkeys

The owner can call the editor actions directly, bind individual definitions
from `editor.softKeys`, or compose the default `editor.presentationKeys` and
`editor.rightKeys` maps into its final bindings. Definitions stay stable and
read current editor state through the existing
[softkey predicates](screen-stack.md#screen-owned-softkey-contract). The screen
owns composition, collision precedence and navigation lifecycle.

| Slot | Action | Behavior |
| --- | --- | --- |
| R4 | Previous | Selects the preceding row, starting at the last saved row when there is no selection. Enabled when a previous row exists. |
| R5 | Next | Selects the following row or returns to new-line mode after the last row. Enabled while a row is selected. |
| R6 | Insert | Inserts a committed blank row above the selected line and selects it for editing. Requires a selection and write access. |

On the Presentation Options page, the editor provides these bindings.

| Slot | Action | Behavior |
| --- | --- | --- |
| R1 | Follow | Centers the executing row in the source list as closely as the start and end of the source allow. |
| R5 | Format | Adds display spacing between numeric words, for example `G1X10` appears as `G1 X10`. The source and input retain their text. |
| R6 | Executing | Shows the executing row's green marker and background. A selected row retains its selection background. |
| R7 | Sent | Shows the last-sent row's blue marker. |

Navigation softkeys repeat. The four display toggles default to on and act
once per press. The caller supplies resolved one-based positions through
`GCodeLineDecorations`. The executing and sent markers share a gutter column.
When both are visible on the same row, the executing marker takes precedence.
Follow scrolls when enabled, when the executing position changes or when the
list resizes. It uses the measured row height, including wrapped text. It works
even with the executing marker hidden and leaves selection and drafts intact.
Manual scrolling remains available between updates. Without a valid executing
position, Follow leaves the viewport alone.

The first marker column after the row number is reserved for breakpoints.
The caller owns execution progress, source matching and stale-status
interpretation.

## Syntax definitions

Desktop `ui.syntax.SyntaxDefinitions` loads editable UTF-8 JSON files from
`syntax/` under the [per-user configuration root](architecture.md#desktop-configuration).
Application startup seeds missing defaults independently. Restart to apply edits. Existing files, including invalid
ones, stay untouched. A missing or unreadable directory uses bundled defaults.

- `gcode.tmLanguage.json` defines G-code, including compact words, comments,
  parameters, string registers, bracket expressions and O-word control flow.
  The default language applies when there is no filename.
- Each additional `*.tmLanguage.json` can register extensions through
  `fileTypes`, for example `["nc", "macro"]`. Matching ignores extension case.
  Additional files take precedence over defaults, with the last filename in
  lexical order winning ties. Unrecognized extensions receive plain text.
- `grbl-commander.tmTheme.json` defines foreground colors and font styles.
  An additional `*.tmTheme.json` takes precedence in the same filename order.
  The selected theme overlays the bundled dark palette. Use TextMate
  `settings` or VS Code `tokenColors` with scope selectors.

The JVM tokenizer uses kotlin-textmate-core and Joni. Use trusted definitions.
Malformed JSON is skipped and unsupported regular expressions may never match.
Highlighting is lexical. Colors say nothing about command validity or controller
support.

## Token index

Each `SourceTokenizer` serializes access to one compiled grammar on
`Dispatchers.Default`. The persistent index holds source ranges, scope stacks
and the outgoing TextMate state for every row. It retains the exact immutable
source snapshot used to build it. Repeated requests for that snapshot reuse
the result.

For a single edit against the indexed snapshot, processing starts at the
affected row and stops when the unchanged suffix has the same incoming state.
This includes whether each open rule consumed the line ending, which affects
whether `\G` can match at the start of a subsequent line.
Insertion and deletion shift the corresponding index entries. A replacement
source or missed intermediate snapshot requires a full scan. Cancellation
between rows leaves the last complete index intact.

## Displaying highlighted source

Program supplies the opened filename to `Render`, including the name returned
by the first save. MDI and untitled buffers omit it and use G-code. Each editor
retains its own tokenizer and index across mode switches. While displayed, it
requests an index for the entire buffer on source or language changes. Rows
stay readable in plain text until a matching result is available. Leaving the
view cancels pending work and returning requests the current snapshot.

Only composed rows resolve token scopes against the current theme. The editor
keeps its selection and execution backgrounds. Format joins styled source
slices with spaces, preserving the ranges within each word. Scrolling, resizing,
selection, execution markers, styling and Format leave tokenization alone.
Drafts, validation, clipboard text, file writes and execution use unstyled text.
