# Desktop UI layout

GRBL Commander uses a persistent operator-interface shell implemented with
Compose Multiplatform Desktop.

## Persistent shell

| Region | Responsibility |
| --- | --- |
| Header | App identity, mode selection, current context, and connection health |
| Workspace | Content from the active retained mode stack |
| Bottom softkeys | Eight fixed positions, F1–F8 |
| Right softkeys | Eight fixed positions, R1–R8 |

The header spans the window. The right bank spans the workspace and bottom bank.
The workspace and bottom bank share the remaining width. The header is 78 dp high.
Both banks use the same tile size at a 4:3 width-to-height ratio. Tiles grow to
the largest whole-pixel size that fits both banks, including their gaps and padding.
The minimum gap is 30% of the tile height, rounded to a whole pixel, matching
the ordinary spacing ratio of the [touch keypads](keypads.md#sizing-and-spacing).
F1–F8 and R8 align along the bottom. Surplus width is shared across all eight
gaps, including F8–R8. Surplus height is shared across the seven R1–R8 gaps.
Gaps on each axis differ by at most one pixel. At 1× density tiles measure
80 × 60 at 1024 × 720 and 124 × 93 at 1680 × 1050.

The left, right and bottom edge insets are 8 dp. R1 starts 9 dp below the
header. The right bank reserves only the tile width, the right inset and
half the minimum gap (rounded down in pixels) toward the workspace.
The bottom bank reserves the tile height plus 8 dp above and below.
The workspace receives the remaining width and height.

The native window reserves a minimum client area of 1024 × 720 logical pixels.
The outer minimum also includes the platform's title bar and borders.
Verify legibility and clipping at both configured [screenshot sizes](ui-screenshots.md).

`AppShell` accepts workspace content and optional header controls. `ShellState`
carries display-only header information, including [connection health and freshness](controller.md#session-and-execution-ownership).
The header context includes the selected endpoint. The shell renders the active stack's softkeys outside the workspace
input boundary. A [global dialog](dialogs.md#global-dialogs) takes over both banks while visible.

The workspace, icon and header use bundled Compose Resources from
`src/main/composeResources/drawable`.
`grbl_commander_icon.png` (384 × 256) preserves transparent corners and
`grbl_commander_splash.jpg` (1024 × 768) supplies the splash. Use the typed
`Res.drawable` accessors with `org.jetbrains.compose.resources.painterResource`.
The deprecated classpath `androidx.compose.ui.res.painterResource(String)`
API is unsupported for these assets. Images retain their proportions with `ContentScale.Fit`. The window manager
determines how it displays the application icon.

## Operator interaction and modes

The shell supports touch, keyboard and mouse. The header selects Program,
Manual, MDI or icon-only ⚙ Util. The Util control has accessible name
"Util" and indicates selection through semantics and color. Mode switches
use [retained stacks](screen-stack.md#independent-mode-stacks) and leave
controller execution unchanged.

Util provides the live Terminal and controller connection settings. Program
provides the welcome screen, [file browser and program editor](programs-macros-tools.md#program-file-explorer).
Manual shows the shared [digital readout](machine-operations.md#digital-readout-and-work-coordinates)
in its upper-right workspace and exposes Home (F5), Unlock (F6) and Soft Reset
(F7). The [virtual MPG wheel](virtual-mpg.md) sits at the lower right.
It targets 60 dp of clearance from the readout and the bottom and right
workspace edges. The margins shrink to preserve a 307 dp diameter at the
minimum window size, where the wheel aligns with the readout's right edge.

To jog with the wheel, select a confirmed axis and an increment in controller units in
**Jog setup**, then drag the wheel. The axis choice belongs to the controller
session. The increment belongs to the Manual workspace. The five shortcuts
select powers of ten from 0.001 to 10. The read-only field shows the active
increment. The − and + buttons step through 1, 2 and 5 per decade within
those limits (for example, 0.01, 0.02, 0.05, 0.1). The wheel requires a
confirmed axis and an enabled [jog handler](machine-operations.md#jogging).
Turning the wheel forwards signed ticks to the handler.

Manual reads the active session's confirmed axes when controller state changes.
The selector updates on axis confirmation without waiting for another status
report. It follows firmware order and skips unknown axis words. A change
to the reported mapping interrupts a held wheel gesture. Additional confirmed axes have a pair
of direction keys beside Z in that order. Scroll the selector or the pairs
horizontally when needed. XY and Stop stay fixed. Check the active parser
mode before jogging. The same increment represents inches in G20 and
millimetres in G21 for linear axes. See [feed and rotary units](grbl-session.md#jogging-and-cancellation).

Below Jog setup, all direction keys use the same increment
and feed as the wheel. Jog and increment adjustment buttons measure at least
one [grid unit](layout-grid-unit.md) in each dimension. The jog buttons use
0.3-unit gaps within each group and 0.6 units between groups.
Each click or tap selects that axis for the wheel
and requests one signed step. Holding a button does not repeat the step.
Directions require a confirmed axis and an enabled handler. Outside wheel
capture, the central **Stop** button is available while the handler reports
[jog activity](machine-operations.md#jog-activity), including before the
first Jog report. It rechecks activity and the session on activation
because [Jog Cancel can discard unread input](research/manual-jog-cancellation.md#firmware-evidence).
It is not a program stop.

During a wheel gesture, the axis and increment stay fixed and the
[exclusive pointer input](screen-stack.md#exclusive-pointer-input) contract
isolates the rest of the UI, including Stop and Reset. Releasing or interrupting a
gesture that submitted pulses requests Jog Cancel. Ordinary input resumes
immediately while cancellation is processed.

Jog failures stack over Jog setup
below the logo, newest first. Each notification fades out after 10 seconds.
Consecutive identical messages share one notification and restart its timer.
Tap it to dismiss it early without activating a covered button.
Scroll the stack to read older messages. The direction buttons and Stop stay clear.

The increment controls span the same width as the jog buttons below them.
The MPG debug console sits between the jog buttons and the wheel.
It shows the latest 500 emitted pulses, numbered
from 0001 per session. Each line marks clockwise travel with
`>` and counterclockwise travel with `<`. Manual plays a short synthesized
click for each pulse in either direction. Manual prepares the mixer during
composition. Only the active, uncovered Manual screen opens the audio device
and streams audio. Leaving or covering Manual discards any remaining click
and closes the stream without clearing the pulse log.
Overlapping clicks mix into the same output stream with a peak limit. Pulses
in the same 2 ms audio block can sound like one click, with no queued replay.

MDI provides a temporary buffer for [editing and execution](programs-macros-tools.md#editor-execution).
See the [machine operations guide](machine-operations.md) for shared execution.

## System guides

- [Screen navigation, mode stacks and softkeys](screen-stack.md)
- [Desktop dialogs](dialogs.md)
- [Workspace grid sizing](layout-grid-unit.md)
- [Virtual MPG wheel and input fixture](virtual-mpg.md)
- [CNC and text touch keypads](keypads.md)
- [Controller connection and settings](controller-connection.md)
- [Util Terminal and traffic diagnostics](terminal.md)

See [Compose Multiplatform](https://www.jetbrains.com/compose-multiplatform/)
for the desktop UI framework.
