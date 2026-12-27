# Machine operations

## Planned workflows

Future workflows can represent homing, probing, controller-hosted
program execution and other controller work through an operation. They can
use completion criteria appropriate to the work involved.
[Program and MDI](programs-macros-tools.md#editor-execution) use line-based
operations.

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

`controller.jogging` exposes one core `JogHandler`. Its axis and per-step overrides
use the protocol `Axis` word independently of report order. Its defaults are X,
a step of 0.01 and F600 in [controller units](grbl-session.md#jogging-and-cancellation). Select the axis, step length and feed
independently. The caller translates device events into these inputs.

| Input | Behavior |
| --- | --- |
| `step()` | Request one finite move. A signed length, axis or feed override applies to this call only. |
| `step(continuous = true)` | Renew bounded moves in the direction given by the sign of the length. No pulses are required. |
| `pulse(direction)` | Apply the stored settings for one tick. Only +1 and −1 are valid. |
| `jogCancel()` | Clear pulse history and stop renewal. Request Jog Cancel even without a tracked jog. |

The [desktop Manual workspace](ui-layout.md#operator-interaction-and-modes)
offers confirmed jog axes in firmware order and shares the handler's axis, increment and feed between the direction buttons
and the wheel. Each direction activation selects the axis and calls `step()`
with a signed length. Each virtual MPG tick calls `pulse()`. Manual calls
`jogCancel()` on **Stop** or when a gesture that submitted pulses ends or
is interrupted.

The application must call `jogCancel()` on release, focus loss or interruption
of the input that owns motion. An explicit continuous request has no pulse
deadline.

### Jog activity

`DefaultController` publishes the current machine session to the jog handler.
`DefaultJogHandler` subscribes directly to that session's state and switches
subscriptions when the session changes. It reads the current session at
submission time even if the subscription switch is still pending.

`JogHandler.jogging` is a read-only `StateFlow<Boolean>` that starts false.
It becomes true when the handler submits a move to the session or observes
Jog. A step still in the input queue does not count as a submitted move.
The flag describes potential motion. It neither confirms physical motion
nor grants permission to send a command.

While a jog reply is pending, a non-Jog report cannot end activity. After
the last `ok` or `error`, the handler requires a non-Jog report with a
sequence greater than the last report preceding that reply. This includes
a report already received when the caller resumes. A short move can finish
without the host ever observing Jog. If a reply sequence is unavailable,
the current sequence at completion serves as the boundary.

A successful [Jog Cancel](grbl-session.md#jogging-and-cancellation) can
retire outstanding moves without their replies. A later submission or
newer Jog report takes precedence over the cancellation result. An
unconfirmed or unsent cancel alone does not clear activity. Abandoning a
transmitted line can advance the command epoch without confirming a stop.
If the jog call ends without a reply, only a non-Jog report newer than
that interruption can clear activity by status. A confirmed cancel, an
observed reset or a disconnect can still retire the pending moves directly.

### Session access

`jogging.enabled` is true exactly when the reported state is Idle, Jog or
Tool. This matches the jog states in [upstream grblHAL](https://github.com/grblHAL/core/blob/bf39ad2/system.c#L242)
and the [FlexiHAL fork](https://github.com/skasti/grblHal-core/blob/e22aa46/system.c#L180).
Steps and pulses also require the handler to have finished recovering from any
Jog Cancel. Jog Cancel is independent of this flag.

The handler calls [MachineSession.jog and jogCancel](grbl-session.md#jogging-and-cancellation)
directly. A program retains its operation during a manual tool change.
The operator can request another move in Jog or on return to Tool without
waiting for Idle. The session handles command ordering and reply correlation.

A finite step forwards the signed displacement. Continuous input requests
200 ms of travel at the selected feed per segment (2 units at F600).
After acceptance the handler delays 200 ms before requesting the next
segment while enabled. All segments of a continuous jog use the session's
normal-command epoch captured at the start of that jog. An epoch change
ends renewal even if the controller returns to Idle between segments.
This pacing does not establish physical completion
or bound braking distance.

### Incremental steps

Finite `step()` requests and incremental pulses share one worker. It submits
the first move immediately, then waits for each session reply before sending
the next move in order. Up to five steps can wait behind the submitted move.
The handler drops incoming steps when full and discards waiting steps aged
200 ms or more. These limits do not bound travel already submitted to the
session or accepted by the controller.

Five rapid single-unit steps request five separate moves if replies arrive before
the queued steps expire. Explicit steps never contribute to pulse cadence.
Switching between steps and pulses or changing direction, axis, length or
feed on the next request discards waiting steps. Continuous jogging,
cancellation and session replacement also discard them. If a submitted step
is rejected, the handler reports the rejection through `failure` and discards
all waiting steps in the same session and command epoch, even if the input
changed while awaiting the reply. Steps cannot carry over to another command epoch.

### Pulse cadence

For one direction and settings, keep the last second of monotonic arrival
times. With at least two ticks, enter continuous mode when the mean interval
is at most `60 × stepLength / feedRate` seconds. In continuous pulse mode,
one coroutine monitors the time since the latest pulse. It waits until
twice the nominal interval has elapsed, clamped to 50–200 ms. If another
pulse arrives, the same coroutine waits the remaining time from that pulse
before checking again. Expiry requests cancellation for the pulse series'
original command epoch, even during a pending jog reply. If reset or another
event has changed the epoch, the monitor clears local input without sending
Jog Cancel. Reversal, cancellation and disconnect stop the monitor and
segment renewal and clear the pulse history.

If the controller rejects a continuous jog segment, the handler stops
renewal, cancels the inactivity timer and clears pulse history locally.
It preserves the rejection without sending Jog Cancel. Earlier accepted
segments may still be moving. The next pulse starts a fresh sequence with
one incremental step. Further pulses can trigger continuous jogging again
without waiting for the old deadline.

### Outcomes

Observe `jogging.failure` for `ControllerActionException` with reason
`NOT_SENT`, `REJECTED` or `UNCONFIRMED`. Both `jogging.jogCancel()` and
`Controller.sendRealtime(JOG_CANCEL)` request cancellation from the session,
including when no local jog is tracked. The session checks the command epoch
before the handler cancels local work. Otherwise, interrupting a worker that
is awaiting a line reply could advance the epoch and invalidate its own
Jog Cancel. The handler discards queued steps and stops renewal without
waiting for confirmation. Both paths allow one second for confirmation to
accommodate deceleration and status polling.
Requests received during a pending cancellation share its result and send one
Jog Cancel byte in total. A new request can retry after that result.

The handler uses three states to decide whether to admit jog input.

| State | Steps and pulses |
| --- | --- |
| `READY` | Use the normal controller-state checks. |
| `CANCELLING` | Drop input while waiting for the shared cancellation result. |
| `RECOVERING` | Return to `READY` on fresh input if the controller is in Idle or Tool and ordinary command correlation is synchronized. After an unconfirmed cancellation, require a status report received after the attempt finished. |

Dropped input does not contribute to pulse cadence. A cancellation from a
replaced session cannot publish an outcome on the current jog handler.
Use Jog Cancel only for jogging because firmware can
[discard unread input](research/manual-jog-cancellation.md#firmware-evidence).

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

Screens pass the shared Controller and a layout modifier to
`DigitalReadout(controller, modifier)` in `ui.components.controls`. The control
observes Controller state and rechecks freshness and firmware axes even when
reports stop. Its internal `DigitalReadoutPanel` renders the mapped
`DigitalReadoutState` without a Controller dependency. Manual, MDI and Program
share the same WCS controls. The active system uses the selected softkey
style. The WCS row distributes square one-unit keys evenly between the
left and right insets, with at least the standard
[keypad spacing](layout-grid-unit.md) between buttons. The frame
reserves room for seven keys, six individually rounded gaps and the side
padding. The arrow to the right of G59 stays visible and is dimmed and disabled
when selection is unavailable or no other extended system can be selected.

Axes appear in firmware order, two to a row when space permits. Each group
contains a square one-unit axis key, a prominent work coordinate, and its machine coordinate
in smaller type and parentheses. The digits are aligned and use three decimal
places, or four when the presentation state specifies inch precision.
Each column sizes its text for a minus sign, three integer digits and the full
fraction, including parentheses around machine coordinates. The font size
stays stable as positions change. Missing and non-finite
values appear as `—`. Normal readings have no extra status label. A full-width
warning bar above the WCS tiles centers black `STALE` text on yellow or white
`DISCONNECTED` text on red. Stale readings stay visible in muted colors.
Disconnected and unavailable states show
placeholders for coordinates and clear the WCS highlight.

The caller sizes and places the control with its Compose modifier. Narrow
panels show one axis per row. The axis list scrolls when it exceeds the available
height, with the WCS row and status still visible. The standalone MDI fixture
uses the width of the CODE and NUM+ keypads and the space above them. The
[production MDI workspace](programs-macros-tools.md#local-mdi-editor) uses the
same control during editing and execution. Manual displays it in its upper-right
workspace. The control sends no status requests.

The readout follows firmware order and reads the
[session's resolved positions](grbl-session.md#coordinate-observations)
by reported axis. A label that no longer matches its slot shows a placeholder.
It uses the existing status updates and [Controller freshness policy](controller.md#session-and-execution-ownership).
While connecting, waiting for a report or missing axis metadata, the panel
shows unavailable data. A failed or closed connection counts as disconnected.
No axis labels are inferred from position counts or carried across sessions.

G54–G59 are direct choices. When firmware reports an extended system in
`supportedWCOs` or as active, the arrow opens a popup
menu listing the observed G59.1–G59.3 choices. The menu opens below the
arrow, aligned with its right edge, and overlays the coordinates without
moving them. The arrow tile shows the active extended code.

Selecting a system or tapping outside the menu closes it. The menu also
closes when the session changes, selection becomes unavailable or the
[screen becomes inactive](screen-stack.md#screen-navigation), including
when a global dialog opens.

A live DRO delegates selection to [Controller.changeWCS](controller.md#operator-actions).
The MPG gesture lock disables the controls. Choosing the active system sends
nothing. Acknowledgment alone leaves the highlight unchanged. The window
reports command failures through its shared operator feedback.

Status reports do not identify their units, so the readout uses its
three-place default. Modal G20/G21 cannot
establish report precision. Feed, spindle and override readouts are planned.

### Zeroing a work axis

In Manual, MDI and Program, tapping a confirmed axis key requests zero for that work
axis in the displayed coordinate system without a confirmation dialog.
The DRO retains the firmware slot with each reading. Unknown labels remain
visible without zero or edit actions. Only protocol axis
words (X, Y, Z, A, B, C, U, V, W) can be sent. The button requires a live, finite work coordinate,
a known WCS and a connected, synchronized controller in Idle or Tool with
no alarm, reset or active operation. An exclusive MPG gesture blocks input.

The shared DRO builds the command and checks its admission conditions.
It uses `ComposableController.request` for window-scoped execution and
failure reporting. The DRO calls `Controller.executeLine` with `G10 L20`, the displayed WCS
as P1–P9 (G54–G59.3) and one axis word, for example `G10 L20 P2 Z0` for G55.
Admission rechecks the session, WCS, axis at the captured slot and controller state. The command
requests no motion. Firmware accounts for G92 and tool length compensation
when calculating the stored offset for the specified axis
([grblHAL](https://github.com/grblHAL/core/blob/bf39ad25b71159b59b8ad602e3c36f0767b57b48/gcode.c#L3168-L3179),
[FlexiHAL](https://github.com/skasti/grblHal-core/blob/e22aa46c0839e2990cc822bd888d8df9fe0fb0a2/gcode.c#L2284-L2295)).
The readout follows controller reports even after acknowledgment. Command
failures use the window's shared operator feedback.

### Editing a work coordinate

Tap a confirmed work value under the same conditions as zeroing to open
the numeric editor. Machine coordinates in parentheses are read-only.
The field starts with the displayed value selected. Enter a signed number
in DRO units using up to nine digits and a decimal point or comma.
R1 **1/2** halves the field without writing to the controller. F8 cancels.
F1 or keypad Enter applies the field with the same single-axis G10 L20
command as zeroing. Relative adjustments are planned.

To locate a midpoint, zero the axis at the first edge and touch the
opposite edge. If X reads 13.700, R1 previews 6.85. Confirming places
work zero halfway between the touches. Approaching from the other
direction gives −6.85 for a reading of −13.700.

For a nonzero value the DRO queries `$13` for report units and `$G`
for program units. When they differ, the DRO converts linear values and
keeps rotary values in degrees. For the fourth and subsequent axes it
reads `$376` only when conversion might be needed. Bit zero selects the
fourth axis in report order, bit one the fifth, and so on
([grblHAL](https://github.com/grblHAL/core/blob/bf39ad25/settings.c#L1847),
[FlexiHAL](https://github.com/skasti/grblHal-core/blob/e22aa46c/settings.c#L1813)).
An unavailable or invalid required mask blocks the write. Missing or rejected unit reports block the
write. The [grblHAL settings](https://github.com/grblHAL/core/blob/bf39ad25b71159b59b8ad602e3c36f0767b57b48/settings.h)
and [FlexiHAL settings](https://github.com/skasti/grblHal-core/blob/e22aa46c0839e2990cc822bd888d8df9fe0fb0a2/settings.h)
define setting 13 as report inches. Each command rechecks the zeroing
conditions, original session, command epoch, WCS and selected work
position against the latest report. These are separate command admissions,
so keep the machine stationary and avoid concurrent changes from other senders.

## Planned workspaces

| Workspace | Planned responsibilities |
| --- | --- |
| Manual | Jogging, homing, positioning and coordinate setup |
| Program | Toolpath preview and controller-hosted execution |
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

[Host-streamed line tracking](programs-macros-tools.md#host-streamed-line-tracking)
maps explicit and generated wire numbers to original source rows.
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
By default, `Controller.executeLine` accepts fresh synchronized Idle, Alarm
or Check, subject to session protocol admission. [Operator actions](controller.md#operator-actions)
use their own state criteria. The workflow completes on the correlated reply
or an explicit failure. An acknowledgment can precede physical completion.
The next request can therefore see a fresh Idle report from before motion began.

Post-connect runs firmware, parameter and parser-state queries in configured
order. Like other normal lines, these queries wait for a reply without a
deadline. The procedure may intentionally reset after explicit manual consent,
keep its reservation while the reset handshake runs, and create a fresh
buffer from the epoch returned by the session. Failure skips queries.
A correlated query rejection is recorded before the next query. An
interruption, external reset, alarm or ambiguous result ends the
sequence. Callers that hold the workflow can read its results. Firmware replies
are available in the [session traffic](grbl-session.md#communication-events).
The machine snapshot exposes connection health and command synchronization.

Procedures can reserve normal dispatch through cleanup, such as restoring a
working directory. A cleanup command requires the same live session and
usable buffer epoch. A late response cannot restore an invalidated buffer.
