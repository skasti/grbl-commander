# Machine operations

## Line-based operations

`ControllerConnection.startOperation` starts a line-based run against the
current session. The returned `Operation` identifies the session, the run,
its source workflow and the caller's source ID. `Operation.Source` is a
string-backed value with constants for MDI and Program. Callers can supply
other values such as `Operation.Source("COMMAND")`. The operation retains
an immutable copy of the source lines and exposes its latest progress through
a read-only state flow.
Line positions in progress are one-based. The connection exposes the latest
operation handle and whether a run still reserves normal dispatch.

Starting requires a fresh, synchronized Idle report and exclusive normal
dispatch. A run excludes Terminal and other operations from admission through
physical completion. Post-connect queries must finish before a run can start.
Status polling and permitted realtime controls remain available. A Hold report
pauses dispatch of further blocks. Cycle Start can resume a confirmed Hold:0,
and streaming continues when the controller reports Run or Idle.

The operation projects the [session buffer's progress](controller-connection.md)
onto its source lines. It preserves explicit N words, ignores ambiguous
duplicates and can add N words to batches composed entirely of simple G0/G1
blocks when they fit the line length limit. Blocks outside that subset are sent
as written. Line reporting depends on the controller configuration. An absent
or unmapped Ln clears the active line.

The elapsed duration is the sum of intervals between consecutive fresh reports
that identify the same line and both report Run. A first observation begins at
zero. Intervals touching Hold are excluded. Missing, stale or unmapped reports
clear the estimate, and a skipped sample starts a new estimate. The report
timestamp is available with the progress for clients displaying freshness.

The final OK leaves the operation active until a later fresh Idle report arrives.
A correlated error fails the operation at the reported line. Alarm, reset, loss
of command correlation, command timeout and disconnection interrupt the run.
A stale status report clears execution progress while the run waits for fresh
status or an explicit reset or disconnect. For a stopped run with a connected
session, a subsequent synchronized Idle report releases normal dispatch.
The operation handle retains its outcome across reconnects.

## Planned workflows

Future workflows can represent homing, jogging, probing, controller-hosted
program execution and other controller work through an operation. They can
use completion criteria appropriate to the work involved. The desktop Manual
screen uses local demo state. [MDI](programs-macros-tools.md#mdi-execution)
uses line-based operations.

## Global controls

Cycle Start, Feed Hold, Reset and overrides should be available through shared
application actions.

Their behavior depends on the active operation and actual controller state, not
solely on the currently displayed UI mode.

For example, Cycle Start may start a prepared MDI buffer, start a selected
program, or resume an operation held by the controller.

The UI must clearly distinguish starting a new operation from resuming an
existing one.

## Jogging

Jogging uses the controller's dedicated jogging protocol when available.

Jogging should support both incremental and continuous forms.

Continuous jogging must account for touch release, cancellation, application
focus loss, connection interruption, and delayed input events. Its safety must
not depend exclusively on receiving a touch-release event.

## Operator interaction

Controller messages and state transitions may require operator intervention,
particularly during tool changes and macros.

The planned operator-interaction system should handle:

- Informational messages.
- Warnings and alarms.
- Program pauses.
- Tool change instructions.
- Actions requiring explicit operator confirmation.

Messages are not automatically interpreted as blocking requests. Resumption and
acknowledgment must follow the controller's actual protocol and state.

## Digital readout and work coordinates

The planned DRO should remain visible in most operating contexts.

It should display the position of every available axis in both machine coordinates and
the active work coordinate system.

Where permitted, coordinates can be edited through context-sensitive actions,
including:

- Set to zero.
- Set to a specified value.
- Halve the displayed coordinate value.
- Apply a relative adjustment.

Editing a work coordinate changes the appropriate coordinate offset. It must not
implicitly request machine movement.

Machine coordinates are read-only during normal operation.

## Planned workspaces

| Workspace | Planned responsibilities |
| --- | --- |
| Manual | Jogging, homing, positioning and coordinate setup |
| MDI | Editing and executing a temporary program buffer |
| Program | Program selection, editing, preview and execution |
| Probing | Macro-driven probing |
| Macros | Discovery, editing, execution and synchronization |
| Util | Further diagnostics |
| Tool management | Dedicated mode or a workspace accessible from Program and Macros |

Candidate shared components include a G-code editor, unit-aware controls, DRO
and coordinate editor, macro parameter dialogs, tool table and inventory views,
program block navigation and toolpath viewer. Add shared components when actual
workflows establish their contracts.

See [Programs, macros and tools](programs-macros-tools.md) for program execution,
controller-hosted workflows and implementation priorities.

## Source-owned controller operations

`core.controller.Operation` is the abstract single-use execution contract.
An operation owns its resource lifetime, responses to machine observations,
completion and cleanup. The Controller reserves the exact submitted object
until it retires. Desktop workflows use [ControllerConnection](controller-connection.md).

### G-code operations

The source creates and retains `GCodeOperation(lines, source)`. Admission
requires a fresh synchronized Idle report without an alarm. The operation
produces lines incrementally and uses the bounded [command buffer](controller.md).
Progress distinguishes accepted source position, successful writes, uncertain
writes, acknowledgments and mapped execution observations. The final
acknowledgment and a fresh later Idle report from the operation's command
epoch establish physical completion. An invalidated epoch interrupts the
program. A sampled Ln cannot resume it.

An application-requested Feed Hold pauses admission of new dispatch attempts
through the [buffer's gate](controller.md). The operation releases the gate
after an explicit eligible Cycle Start and a subsequent authoritative Run or
Idle report. A controller-reported Hold describes a firmware-managed pause in
motion.
Dispatch can continue during that pause when the operation's gate is open and
the session admits commands.

### Manual commands and post-connect work

`WorkflowOperation<T>` runs a sequential procedure and retains its result.
Manual commands accept fresh synchronized Idle, Alarm or Check, subject to
session protocol admission. The workflow completes on the correlated reply
or an explicit failure. A newer report is required before subsequent admission.
An acknowledgment can precede physical completion.

Post-connect runs firmware, parameter and parser-state queries in configured
order. The procedure may intentionally reset after explicit manual consent,
keep its reservation while the reset handshake runs, and create a fresh
buffer from the epoch returned by the session. Failure skips queries.
A correlated query rejection is recorded before the next query. An
interruption, external reset, alarm, timeout or ambiguous result ends the
sequence. Callers that hold the workflow can read its results. Firmware replies
are available in the [session traffic](grbl-session.md#communication-events).
The machine snapshot exposes connection health and command synchronization.

Procedures can reserve normal dispatch through cleanup, such as restoring a
working directory. A cleanup command requires the same live session and
usable buffer epoch. A late response cannot restore an invalidated buffer.
