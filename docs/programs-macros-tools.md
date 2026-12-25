# Programs, macros and tools

This guide defines requirements for program handling, execution,
controller-side macros and tools. MDI supports local editing and execution.
Program opens, creates and saves files through the [filesystem](filesystem.md).
Controller-hosted execution, Save As, analysis, toolpaths, macro workflows
and tool management remain planned.

## Program File Explorer

On **Program** Welcome, only **R1 Open file** is enabled. It opens the
shared [File Explorer dialog](dialogs.md#file-explorer). Each successful read
shows the filename and opens the program read-only. Cancelling or failing to
read a file preserves the current program and editor state.
Once a file opens, Program stays in the editor. Use R1 to open another file
or R3 to start an untitled program.

Program assigns configured native folders to **R1–R3** by slot and the
connected CNC's **Controller** folder to **R4** when
[storage is available](filesystem.md#grblhal-controller-storage). Native folders resolve in
parallel. The first available readable native folder opens automatically.
A later result leaves the current selection in place. Controller opens
automatically only when no native folders are configured. Its listing shows
mounted volumes. **Refresh** while viewing Controller rediscovers its volumes.

From the editor, **R3 New** starts an editable, empty **Untitled** buffer.
The first **R2 Save** asks for a writable folder in File Explorer. Browse
to the destination, select **F1 Use folder**, enter a filename and choose
**F1 Create**. This writes the committed lines without replacing an existing
entry. Cancelling or failing either step keeps the editor and cancels pending
navigation. After creation the file is the target of subsequent saves.

**R7 Edit** toggles the input and keypads when both the file and its parent
folder allow writing. Turning it off retains the selection, draft and caret.
Press **Enter** to commit a line to the program. **R2 Save** writes the
committed source to the open file, including when editing is off. It is
available only while the source differs from the last successful read or save.
Program retains UTF-8 byte order marks and existing line endings. Saving
terminates an empty final row so it survives reopening.

Selecting a replacement file or pressing **R3 New** with unsaved changes
opens a [workspace dialog](dialogs.md#basedialog-and-modaldialog). **Save**
continues after a successful write. **Discard** proceeds without writing.
**Cancel** keeps the editor open. A failed save displays the error and keeps
the changes available for retry.

![Program in read-only mode](https://raw.githubusercontent.com/skasti/grbl-commander/pr-assets/main/program-editor-view/1024x720.png)
![Program with editing enabled](https://raw.githubusercontent.com/skasti/grbl-commander/pr-assets/main/program-editor-edit/1024x720.png)

## Shared editor workspace

Program and MDI each own an independent [G-code editor](gcode-editor.md).
`mode.shared.ProgramEditor` lays out the editor and the upper-right
[digital readout](machine-operations.md#digital-readout-and-work-coordinates).
The left editor column uses up to 40% of the workspace width, capped at
600 dp. It shrinks to fit beside the readout and visible keypads. Surplus
space stays between the editor and the right-aligned controls.
The readout occupies 40% of the workspace height or the space required for
the WCS row and three axis rows with full padding, whichever is greater. Its width is at least
four thirds of its height and accommodates the full WCS row.
CODE and NUM+ sit side by side beneath it with one grid unit between them.
Program leaves that space empty in read-only mode. **R4 Previous** and **R5 Next** navigate in either mode.
**R6 Insert** adds a blank line above the selection when editing.
**F8 Edit tools** switches the bottom bank from machine controls to
[F1 Select lines and F2 Copy](gcode-editor.md#copying-source-lines).
F3–F7 are blank on this page. Press F8 again to restore the machine controls.
Edit tools is available for read-only files and while the other editor owns
the active operation.

**R8 Presentation Options** switches the right bank to display controls.
R8 stays selected on that page and returns to the main page. Each editor
retains both pages independently. **R5 Format** affects only the display.
Switching modes retains source, editing state and keypad pages without prompting.

## Local MDI editor

MDI uses the editor's default line validation and display softkeys. Committing
a line is local. The keypads remain visible during execution.

## Editor execution

On the standard bottom page, F1 is labeled **Cycle Start**. When the controller is Idle and no operation is
active, it starts a [G-code operation](machine-operations.md#g-code-operations)
from a snapshot of the committed editor lines. The shared `ProgramEditor` screen
uses `CommandSource.MDI` for the temporary buffer and `CommandSource.Program(fileName)`
for an open file. Press Enter to include the current input draft in the source
before starting. Program streams from memory even for controller files. It
neither saves nor reloads the file. Read-only files can run. The same line
validation applies in both modes. An empty buffer cannot start. Blank rows
are sent and acknowledged in order, so markers and errors retain their source
positions. A trailing blank row still requires its acknowledgment followed by
a fresh Idle report.

Each editor retains its own progress across mode changes. When its operation
starts, the editor clears any copy range and shows the machine controls.
The shared `ProgramEditor` uses `editingLocked` while that editor's operation
is the Controller's [active operation](controller.md#session-and-execution-ownership).
This disables editing, F8 Edit tools, range selection and line copying through
all inputs, including during Feed Hold and manual tool changes. Global dialogs
retain their own softkeys. Single-line selection, navigation, scrolling and
Presentation Options remain available in the editor.

Program also disables Open, New and Save during its run. When the operation
ends, the editor restores access to Edit tools and retains the draft and
unsaved changes. The copy range stays cleared. Opening another file clears the previous run's status
and markers. In both modes, **R8 Presentation Options**
offers [R1 Follow](gcode-editor.md#actions-and-default-softkeys) to keep the executing
line near the center of the editor. R6 and R7 toggle the executing and sent markers.

![Program running](https://raw.githubusercontent.com/skasti/grbl-commander/pr-assets/main/program-editor-running/1024x720.png)

F2 sends Feed Hold. F1 requests realtime Cycle Start when the machine reports
Hold or the editor’s active operation has paused dispatch. This includes an eligible
Idle after an external Cycle Start lets the firmware drain its queued moves.
F1 is disabled during Run. Feed Hold remains available while a realtime
Cycle Start request is pending. The session serializes the writes.
Controller, the operation and the session validate realtime requests.

F5 Home requests `$H` and F6 Unlock requests `$X` through
the Controller's [operator actions](controller.md#operator-actions).
[Session alarm rules](grbl-session.md#alarms-and-command-correlation) still apply.
Firmware checks the configuration and interlocks. Acknowledgment alone does
not establish homing or alarm clearance. Neither action triggers another request.

F7 sends Soft Reset immediately and interrupts the active operation.
Starting another run requires an explicit Cycle Start.

A failed controller action opens an acknowledgment
dialog with the action and reason. See [controller action failure dialogs](dialogs.md#controller-action-failure-dialogs).

Each editor displays the executing line only for its exact active operation with fresh machine observations. The elapsed estimate uses wall-clock time since the session first observed the accepted Ln. Rejected starts preserve the displayed run.
The last-sent marker stays available after completion while the row matches the
sent source. Status reports leave the edit selection and draft intact. The
status line shows sampled execution progress when available, reports when the
active line is unknown, and distinguishes a sent or accepted block from
completion. It identifies a rejected line or reports an interrupted run with
unknown completion.

### Manual tool changes

A [transition into Tool](controller.md#manual-tool-changes) opens a global
prompt in any mode, even without an active operation. Controller
acknowledges the request once after activating the prompt. A literal T and M6 on the last
acknowledged Program or MDI block can supply a tool number and optional semicolon comment.
Otherwise the prompt asks for the requested tool without guessing from the
active tool or the last sent line.

After changing the tool, **F1 Cycle Start** continues the same operation.
The prompt remains while firmware still reports Tool. **F7 Abort** requests
[firmware Stop](grbl-session.md#firmware-stop) for the pending tool change. It never
falls back to Reset. A failed acknowledgment leaves Cycle Start disabled.

![Manual tool change](https://raw.githubusercontent.com/skasti/grbl-commander/pr-assets/main/manual-tool-change/1024x720.png)

## Programs and G-code

### Program Model

A CNC program is a first-class application object.

It contains the original source, ordered blocks, optional file identity, editing
state, and analysis results.

Programs may originate from:

- Local files.
- Temporary MDI buffers.
- Controller-hosted storage.
- Generated or imported content.

MDI and Program modes share the same underlying program model and execution
infrastructure.

### G-code Analysis

G-code parsing and analysis are separate from execution.

The planned analyzer should provide the following.

- Syntax and structural analysis.
- Identification of commands, words, expressions, and macros.
- Modal state tracking.
- Block-to-toolpath associations.
- Static extraction of tool requirements and macro invocations.
- Diagnostics for unsupported or unresolved constructs.

The parser must accommodate grblHAL-specific features, including expressions,
variables, flow-control constructs, and extensions where supported.

Follow the [separation of analysis and execution](architecture.md#design-constraints)
when using analyzer results.

Dynamic expressions, controller variables, macro calls, and conditional
execution may prevent complete static interpretation. The analyzer must
represent uncertainty explicitly instead of producing an apparently complete but
incorrect result.

### Toolpath Visualization

Toolpath generation is independent of the UI renderer.

The analysis layer produces geometry and metadata associated with source blocks.

The initial renderer should use Compose Canvas/Skia for 2D and 2.5D visualization,
including axis projections, zoom, pan, rapid/feed distinction, and
selected-block highlighting.

Hardware-accelerated 3D visualization and material removal simulation may be
introduced later behind the same geometry model.

Rendering must distinguish resolved geometry from paths that cannot be evaluated
reliably.

### Program Execution

The execution model should support these strategies.

- Host-streamed G-code.
- Controller-hosted file execution, when supported.
- Single macro invocation.

Each strategy exposes a consistent application-level lifecycle while retaining
its protocol-specific behavior.

Execution progress must distinguish source position, submitted blocks,
acknowledged blocks, and reported controller execution position where available.
An `ok` acknowledgment confirms controller acceptance, not physical completion.
The final acknowledgment alone must not mark a program as finished; completion
requires appropriate controller observations after buffered motion has drained.

#### Host-streamed line tracking

For controllers supporting line-number reporting, the application should track
the actual executing program block through `Ln:<n>` in realtime status reports,
separately from the most recently submitted and acknowledged blocks. On grblHAL,
this requires an `N` word in transmitted G-code and the line-number reporting
option in `$10` (bit 2, value 4). Do not silently replace other `$10` options.

- `LineProgram` indexes positive, unambiguous `N` words by one-based source
  row. It ignores parenthesized and semicolon comments. Duplicate, descending,
  multiple or uninterpretable numbers disable generation for the whole program
  without preventing submission. Unique literal numbers remain available for
  correlation. Zero does not identify an executing row.
- With strictly increasing or absent numbers, prefix unnumbered blocks on the
  wire starting at 1 and continuing after each explicit number. Leave rows
  unchanged when the next explicit number is reached or the maximum is
  exceeded. Blank and comment-only rows, system and user commands,
  program delimiters, block-delete lines and rows without room for the prefix consume
  no generated number. Preserve all source text and explicit numbers.
- Treat `Ln:` as a sampled observation of controller execution, not an event
  emitted for every started or completed source line. Brief motions may pass
  between status reports. Non-motion blocks, macros, and controller-hosted
  execution may not have a one-to-one mapping to source lines. Report an
  unavailable or ambiguous position explicitly rather than inventing one.
- Support large programs (at least 100,000 lines) without imposing a file-size
  limit based on the controller's command or planner buffers. Current grblHAL
  accepts `N` numbers through 10,000,000, which is a line-number limit, **not**
  a program-length limit. Other firmware may impose lower limits. Loading,
  indexing, editing, and rendering large programs should remain responsive.
- Keep ordinary command submission and `ok`/`error` correlation in the
  existing session/command-buffer contracts; consume controller status through
  the same session. Correlate reported execution position with the program at
  the program-execution layer, not within the transport or status parser.
- Handle reset, disconnect, alarm, unexpected status, and lost `Ln:` reports as
  potentially uncertain execution progress. A reported line number alone must
  not authorize an automatic restart or resumption from that source line.

See the [grblHAL realtime report](https://github.com/grblHAL/grblhal_docs/blob/main/content/markdown/04-Reference/01-system-commands-reference.md#realtime-report)
and [grblHAL parser limit](https://github.com/grblHAL/core/blob/master/gcode.c)
for the controller-specific behavior.

## Macro System

Macros are first-class programs executed by the controller whenever the
controller supports the required functionality.

GRBL Commander does not implement a competing interpreter for controller-side
macro logic.

A macro service should cover the following responsibilities.

- Macro discovery and cataloging.
- Source editing.
- Macro metadata and parameters.
- Invocation construction.
- Local/controller version comparison.
- Synchronization and backup.
- Associations with application functions and UI categories.

### Macro Definitions

Macro interfaces are determined by the macro implementation and the controller's
supported argument-passing conventions.

For example, a `G65 P200` invocation follows the interface expected by
`P200.macro`, regardless of whether the caller is a Fusion postprocessor,
another macro, or the user interface.

Optional metadata describes how a macro should be presented:

- Display name and description.
- Category.
- Parameter names, types, units, defaults, and constraints.
- Available operator actions.
- Supported machine configurations.

Metadata may be stored in sidecar files or derived partially from source
comments and static analysis.

The source macro remains executable without GRBL Commander or its metadata.

### Macro-Driven Workflows

Probing and tool-related functions are primarily composed from controller
macros.

A generic macro parameter UI can generate operator dialogs without hardcoding
individual probing operations.

Complex workflows, including tool changes and tool-length probing, remain
controller-owned when implemented by controller-side macros.

Host-coordinated workflows may be supported for operations requiring
application-side interaction, but must explicitly define failure and
interruption behavior.

### Macro Synchronization

Macros may exist in:

- A configured local directory.
- Controller storage.
- An external version-controlled repository.

The synchronization service compares versions, identifies conflicts, and allows
the operator to choose which changes to apply.

Critical macros must not be replaced during execution.

Synchronization should support backups, transfer verification, and explicit
operator approval before overwriting controller files.

## Tool Management

Tool management distinguishes three concepts:

**Program Tool Requirements** describe which tools a particular CNC program
requires.

**Machine Tool Inventory** describes which tools the machine has registered,
their locations, and any available descriptions.

**Tool Geometry and Compensation** describe measured offsets and geometry used
by the controller.

These are related but are not interchangeable.

### Program-Declared Tools

Programs may declare their required tools through macro invocations.

The application can analyze these declarations, resolve them against known macro
definitions, and display a Program Setup view before execution.

The application must not assume that analyzing a declaration means the
controller has registered the corresponding tool.

### Controller Tool Data

The application should support grblHAL tool tables when available, including
their supported offsets, names, and pocket assignments.

It should also support macro-managed tool inventories, as used by custom
tool-management macros.

The domain model should not require a specific tool-table implementation.

Controller-reported data is authoritative for the state and compensation
actually used by the controller. Optional local metadata may enrich the
presentation.

The application must avoid creating competing, silently synchronized sources of
truth for rack assignments or tool offsets.

## Implementation priorities

1. Extend the existing shell, navigation, Terminal and connection foundation
   with DRO, broader global controls and overrides, homing and jogging.
2. Build on the local editor and MDI keypad with real program loading and
   editing, shared program/MDI execution support, host streaming, lifecycle and
   initial toolpath visualization.
3. Add controller file access, macro catalog and editor, metadata, parameter
   dialogs, synchronization, tool requirements, setup and inventory, and
   macro-driven probing.
4. Extend visualization, probing and machine configuration. Add
   controller-hosted program execution, expanded protocol and transport
   compatibility, and optional host-coordinated workflows as capabilities allow.

Add shared components as real workflows need them. See the
[verification strategy](testing.md#verification-strategy) for coverage required
as these features become available.

## References

- [grblHAL SD card and macro plugin](https://github.com/grblHAL/Plugin_SD_card)
- [Existing grblHAL macro examples](https://github.com/skasti/grblhal-macros)
