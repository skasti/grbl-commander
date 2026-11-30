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
The worker claims each send by atomically observing the open gate. A claimed
send can settle while held. The read-only `suspended` property reports either
a caller hold or a controller state that blocks dispatch. Calling `resume()`
releases the caller hold but does not override controller state. Closure permanently
prevents further claims. The worker executes the
line through the session, reports transmission and reply events synchronously
with their source position, and stops on rejection or failure. A successful
write can still have an unknown reply. A failed write can have an uncertain
transmission outcome.

While active, the buffer observes session status and checks the current snapshot
again before each dispatch claim. Only Run and Idle status types open the
controller gate. Hold, Alarm, Door, Sleep, Home, Jog, Check, unknown and missing
states keep it closed. A blocked state pauses queued dispatch without cancelling
a line already sent. A later Run or Idle status opens the gate. This applies
whether the machine entered or left Hold through software or physical controls.
Sending Feed Hold alone does not pause the buffer; the reported Hold state does.
Manual `hold()` and `resume()` remain a separate gate, so `resume()` cannot
override controller state.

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

`run(operation)` atomically reserves the supplied [operation](machine-operations.md#source-owned-controller-operations)
against the current protocol epoch and a synchronized Idle report at most three
seconds old. Controller supplies the parent scope independently of the caller.
Its active-operation flow retains the handle until the operation has finished
and its dispatch worker has terminated.

Controller forwards realtime commands to the current session without validating
Cycle Start against the reported controller state. It does not pause or resume
operation dispatch in response to Feed Hold or Cycle Start writes; the buffer
follows reported machine status as described above. It can resume from a later
usable Run or Idle report caused by either software or physical Cycle Start.
The application-facing `ControllerConnection` applies its own Cycle Start
admission policy; see the [manual command admission contract](controller-connection.md#manual-command-admission).
Reset, replacement, disconnect and shutdown interrupt the operation and await
its cleanup. A session failure or invalidated command epoch also interrupts the
affected operation. Controller forwards session snapshots to the operation;
command-buffer reports carry the snapshot current at the event as well. The
operation consumes these snapshots without reading the session, and ignores
duplicate status observations. It reevaluates the event snapshot after command
results update operation progress.
