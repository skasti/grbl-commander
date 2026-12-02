# Controller execution buffer

The internal `core.controller.CommandBuffer` binds one FIFO and one lazy dispatch
worker to a machine session and its command epoch. Its default queue holds eight
commands plus one held by the worker. One source producer can also be suspended
while enqueueing its next line. The desktop uses the separate
[controller connection](controller-connection.md).

The operation supplies its execution scope and starts the buffer once. The buffer creates and manages its private worker as a child of that
execution. Cancelling the execution retires the buffer even while it waits for
an acknowledgment. Calling `hold()` gates new sends and retains queued and
worker-held lines.
A send already handed to the transport can settle while held. The worker checks
the gate again after obtaining the session writer. If the gate closed while it
waited, the unsent line stays with the worker. The buffer reports transmission
and reply events with their source position. A failure stops dispatch. A
correlated rejection stops dispatch by default. A sequential workflow can
handle rejection explicitly before enqueueing the next command.

The line-based gate opens on Run or Idle and blocks while the machine reports
Hold, Alarm, Door, Sleep, Home, Jog, Check, unknown or missing state. A separate
requested Hold gate stays closed through subsequent reports until an eligible
Cycle Start and a later fresh Run or Idle report. A Hold reported by the
machine independently of a software request follows the controller's reported
Run or Idle transition. Closure permanently prevents further dispatch.

Finishing production drains the FIFO. Closing cancels the worker, discards
queued commands and wakes suspended enqueue calls. Awaiting closure observes
worker termination, including settlement of the in-flight session call.
The session remains owned by the caller. Physical completion and realtime
machine control are separate from this local lifecycle.

## Session and execution ownership

The public `Controller` owns one machine session and publishes its snapshots.
It polls for status every 500 ms after connection, using the session's realtime
writer. Polling skips reset and ends with the session. The session reader
handles report parsing.

The Controller uses one atomic reservation for line-based runs, manual
commands and post-connect setup. `activeOperation` publishes the exact
single-use `ControllerOperation` and retains it until its worker and cleanup
finish. `run(operation)` checks the workflow's readiness policy, including a
synchronized Idle report at most three seconds old for line-based runs.
`executeLine(command)` validates the line and admits a single-command workflow
from fresh synchronized Idle, Alarm or Check. The session applies its protocol
and alarm restrictions at dispatch. After a manual command retires, the next
admission requires a newer status report. An ambiguous write or acknowledgment
can surface as `CommandOutcomeUnknownException`.

`connect(endpoint, intent, resetConfirmed)` uses the endpoint's saved
post-connect choices. A manual attempt with reset enabled requires confirmation
for that attempt. Startup suppresses reset. Setup reserves dispatch before the
connected Controller becomes available to the caller. Connect returns after
the handshake while setup owns its own lifetime. `latestPostConnect` retains
the setup handle and its bounded results for the latest attempt. See
[workflow completion](machine-operations.md#manual-commands-and-post-connect-work).

Status and Feed Hold use the realtime writer independently of command
acknowledgments and queue capacity. A software Feed Hold gates the line run as
soon as it is requested. The reported Hold state remains a separate
observation. Cycle Start rechecks synchronized, fresh Idle or Hold:0 at the
writer. During an active line run, Idle must be newer than the requested Hold.
`resumeFeedHold()` specifically requires Hold:0. Pending setup, reset and
unavailable controller states block Cycle Start.

`stop(operation)` accepts only the current operation, then closes admission
and awaits its sending work before asking the session to stop firmware work.
It returns observable stop evidence or a reason why the outcome could not be
confirmed. A stopped or unconfirmed attempt requires explicit reset recovery
before ordinary work, including across a reconnect. `requiresRecovery` exposes
this Controller admission restriction. See the
[session Stop contract](grbl-session.md#firmware-stop).

Reset, replacement, disconnect and shutdown interrupt the operation and await
its cleanup. A session failure or invalidated command epoch also interrupts the
affected operation. Controller forwards session snapshots to the operation;
command-buffer reports carry the snapshot current at the event as well. The
operation consumes these snapshots without reading the session, and ignores
duplicate status observations. It reevaluates the event snapshot after command
results update operation progress.
