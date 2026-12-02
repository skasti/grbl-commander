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

The public `Controller` owns one machine session. `state` publishes the
session's `MachineSnapshot`, including connection health and the timestamp of
the last observation. `statusIsFresh()` checks connectivity and observation
age. `sessionIdentity` identifies the last attempted session and
`selectedEndpoint` tracks the selected endpoint. `disconnect()` closes the
connection and retains its endpoint. `reconfigure(endpoint)` selects an
endpoint without connecting. A replacement begins after the old handshake,
operation, poller, observers and transport have terminated.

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
for that attempt. Startup suppresses reset and connects at most once before
manual connection or endpoint actions. Setup reserves dispatch before the
connected Controller becomes available to the caller. Connect returns after
the handshake while setup owns its own lifetime. `latestPostConnect` retains
the setup handle and its bounded results for the latest attempt. See
[workflow completion](machine-operations.md#manual-commands-and-post-connect-work).

`sendRealtime(STATUS_QUERY)` requests a report and `queryStatus()` awaits a
subsequent report. Status and Feed Hold use the realtime writer independently of command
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


## Polling and traffic

One status poller starts after handshake, waits 500 ms after each completed
status write and pauses while reset owns its handshake. Alarms and uncertain
normal correlation still permit status requests. The session reader parses
reports and publishes the observations used by Controller and its clients.

`traffic` is a nonblocking stream with 1,024 extra slots. The Controller
subscribes before the connection handshake and collects the remaining session
replay tail during awaited disposal. A 5,000-event history is available
through explicit `diagnosticSnapshot()` calls. Each event carries the selected
endpoint, session identity and source sequence. `trafficCursor` advances by
the source sequence distance so a gap counts the union of upstream and
Controller-stream loss. `droppedCommunicationEvents` reports source
subscriber losses across sessions separately from retention.
