# Machine operations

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

The read-only Compose `DigitalReadout` control in `ui.components.controls`
takes a `DigitalReadoutState` from its caller. Axes appear in caller order,
with the work coordinate emphasized and the machine coordinate alongside it.
The state also carries the active WCS, units, current feed rate, spindle RPM,
and feed, rapid and spindle override percentages. An axis can specify a
different unit, such as degrees on a rotary axis.

Coordinates use aligned monospace digits and a decimal point, with three
decimal places or four if any axis uses inches. Feed uses one decimal place
and the supplied units per minute. Missing and non-finite readings appear as
`—`. The caller supplies the availability state. Live and stale can both
show supplied readings, with stale values muted and labeled. Disconnected
and unavailable states show placeholders for readings while retaining supplied
axis labels and unit metadata.

The caller sizes and places the control with its Compose modifier. The
axis list scrolls when the available height is too small, with the column
headings and telemetry still visible. Headless tests use deterministic data
in an MDI-sized fixture. The [MDI workspace](programs-macros-tools.md#local-mdi-editor)
uses a placeholder. Live DRO integration and persistent placement across modes
are planned.

### Planned coordinate editing

Where permitted, operators will be able to edit coordinates through
context-sensitive actions such as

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

Candidate shared components include unit-aware controls, a coordinate editor,
macro parameter dialogs, tool table and inventory views, program block navigation
and a toolpath viewer. Add shared components when actual workflows establish
their contracts.

See [Programs, macros and tools](programs-macros-tools.md) for program execution,
controller-hosted workflows and implementation priorities.

## Source-owned controller operations

`core.controller.Operation` is the abstract single-use execution contract.
An operation owns its resource lifetime, responses to machine observations,
completion and cleanup. The Controller reserves the exact submitted object
until it retires. Desktop workflows use the application-owned [Controller](controller.md).

### G-code operations

The source creates and retains `GCodeOperation(lines, source)`. Admission
requires a fresh synchronized Idle report without an alarm. The operation
produces lines incrementally and uses the bounded [command buffer](controller.md).
Progress distinguishes accepted source position, successful writes, uncertain
writes, acknowledgments and mapped execution observations. The final
acknowledgment and a fresh later Idle report from the operation's command
epoch establish physical completion. An invalidated epoch interrupts the
program. A sampled Ln cannot resume it.

A fresh Run or Hold observation can advance the mapped executing position only
after acknowledgment. Missing, unmapped or earlier Ln values retain the accepted
position and its session observation timestamp. Retirement clears live execution.

An application-requested Feed Hold pauses admission of new dispatch attempts
through the [buffer's gate](controller.md). The operation releases the gate
after an explicit eligible Cycle Start and a subsequent authoritative Run or
Idle report. The operation publishes this dispatch pause in `Progress.dispatchPaused`.
A controller-reported Hold describes a firmware-managed pause in motion.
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
