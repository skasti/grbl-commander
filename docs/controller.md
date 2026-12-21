# Controller execution buffer

The internal `core.commands.CommandBuffer` binds a bounded FIFO and its
dispatch worker to one session and command epoch. Its default capacity holds
eight queued commands plus the command held by the worker.
`enqueue(command)` waits for capacity and returns. `execute(command)` joins
the same FIFO and waits for that command's correlated reply. Rejected lines
and interrupted or uncertain outcomes are reported separately. A sequential
workflow can choose whether to submit a successor after a correlated error.

The owning operation suspends and resumes admission of dispatch attempts
using `hold()` and `resume()`. The worker checks the gate before each attempt
and retains the next unsent line during suspension. An admitted attempt can
finish, including time spent waiting for the session writer or acknowledgment.
The gate is independent of machine execution modes. The session enforces its
own protocol admission and command correlation.

Finishing production drains the FIFO. Epoch invalidation retires the buffer
and wakes queued producers and result waiters. An already claimed physical
write can settle. Closing the buffer cancels the worker. Both paths
permanently retire the buffer, and local disposal sends no realtime control.

## Session and execution ownership

The `Controller` interface exposes the application’s machine connection.
`DefaultController` owns one machine session. `state` publishes the
session's `MachineSnapshot`, including connection health and the timestamp of
the last observation. `statusIsFresh()` requires a connected snapshot with a
[fresh observation](grbl-session.md#status-freshness).
`state.value.parserState` exposes the [session modal observations](grbl-session.md#g-code-parser-state).
`firmwareInfo` reads build metadata directly from the active session. It
returns `FirmwareInfo.NotQueried` while closing or without a session. Metadata
can arrive independently of a status report and is separate from the snapshot.
`sessionIdentity` identifies the last attempted session and
`selectedEndpoint` tracks the selected endpoint. `disconnect()` closes the
connection and retains its endpoint. `reconfigure(endpoint)` selects an
endpoint without connecting. A replacement begins after the old handshake,
operation, poller, observers and transport have terminated.

The Controller uses one atomic reservation for all operations.
`activeOperation` publishes the exact single-use `Operation` through its
terminal cleanup. Each operation supplies its readiness, execution and
completion policies. `run(operation)` verifies a fresh report and exclusive
ownership before it starts the supplied operation under the session lifetime.
[Manual jogging](machine-operations.md#jogging) uses the session directly and leaves
`activeOperation` unchanged.
`executeLine(command, admission = ::manualReady)` uses a single-command workflow.
A supplied predicate replaces the default and must include the required
protocol and machine state checks. The controller still enforces exclusive
ownership and status freshness. Once an operation releases its reservation,
the next request may use the same fresh report, even if it predates the last
command. Operations that need a later observation wait for it before finishing. See
[operation behavior](machine-operations.md#source-owned-controller-operations).

`connect(endpoint, intent, resetConfirmed)` uses the endpoint's saved
post-connect choices and per-attempt reset consent. Startup reserves setup
without reset. Connect returns after the handshake and after reserving the
post-connect workflow. `activeOperation` exposes the workflow until it
retires. The Controller keeps its public connection state at `CONNECTING`
during this work. Polling and realtime admission still use the live session.

When setup retires, or immediately after handshake if there is no setup,
the Controller uses the available firmware report to initialize the session's
[filesystem](filesystem.md#grblhal-controller-storage) before publishing
`CONNECTED`. Missing storage support leaves the connection usable. The
Controller exposes no storage root in that case and retains the reason for
explicit discovery requests. Failed or closed sessions cannot publish a
new root.

Explicit connection and endpoint actions supersede a delayed
startup attempt. `suppressStartupConnection()` prevents a pending startup from
winning admission and leaves an admitted handshake running.

### Operator actions

The `ControllerAction` interface exposes read-only availability and a
suspending call. `CommandAction` and `ParameterizedCommandAction`
use the `Controller` interface for fixed and argument-derived command lines.
They evaluate availability on demand from the published machine state,
status freshness and active operation. The
[desktop wrapper](screen-stack.md#screen-owned-softkey-contract) exposes an
observable presentation of that value through the same interface. For example,
`controller.home.enabled` reads current availability and `controller.home()`
suspends for a reply. Reading availability reserves nothing. Invocation checks
admission again against the current session before sending.

- `home` and `unlock` use [manual command admission](machine-operations.md#manual-commands-and-post-connect-work),
  including exclusive ownership.
  Home excludes Check. Both actions wait for the correlated firmware reply.
  Acknowledgment alone does not establish physical completion.
- `changeWCS` is a `ParameterizedControllerAction<WorkCoordinateSystem>`.
  Its availability is independent of the target and screen. It requires
  a fresh, synchronized Idle or Tool report without an alarm, completed
  setup and the same exclusive ownership as Home.
  A program retaining ownership during a tool change prevents selection.
  Jog status disables selection. A gesture alone does not reserve an
  operation, so the desktop gesture lock still applies.
  Invocation sends only the chosen code (for example `G59.2`) as an ordinary
  line. Firmware may reject an unsupported system. Success confirms the
  reply. Only modal or realtime observations update the active WCS.
- `feedHold` and `reset` are available after handshake, including during
  post-connect actions. An ongoing reset prevents another reset.
  `cycleStart` requires completed setup and a connected controller outside Run.
  Screens can further restrict when they offer it. The active operation or
  session writer can still decline a request.

These actions return `Unit` on success. On failure they throw
`ControllerActionException` with a reason, message and underlying cause when
available. Caller cancellation propagates as `CancellationException`.

| Reason | Meaning |
| --- | --- |
| `NOT_SENT` | Admission failed or the command was locally rejected before transmission. |
| `REJECTED` | Firmware returned a correlated error. The message includes its code. |
| `UNCONFIRMED` | The command may have reached the machine, but the write or required reply could not be confirmed. |

The lower-level `executeLine()` returns `CommandAcknowledgment`, including firmware
rejections. `sendRealtime()` and `stop()` return [`RealtimeOutcome`](grbl-session.md#realtime-control-and-connection-loss).
Controller and operation admission failures return `Unavailable` with a reason.
After admission, Controller returns the session's outcome. `sendRealtime(STATUS_QUERY)`
completes at the write and `queryStatus()` awaits a subsequent report. For Feed Hold and Cycle Start, the Controller selects the
current session and applies the active operation's policy before delegation.
Feed Hold suspends dispatch for that operation. Cycle Start passes the report
sequence from the session's successful outcome to the operation that approved
it. A change of active operation during the writer wait leaves those
operation decisions attached to the original request. The [session
writer](grbl-session.md#realtime-control-and-connection-loss) checks Cycle Start
against fresh synchronized Idle, Hold:0 or Tool.

### Manual tool changes

Controller detects entry into `Tool` in its session observer, including the
first ready report from a session already in `Tool`. Detection is independent
of the active operation and desktop mode. It excludes reported online automatic changers
and MPG control. With an operator callback registered, Controller invokes
`onToolChange` outside the controller lock, then sends
[`TOOL_ACK`](grbl-session.md#manual-tool-changes) on the observed session.
The callback activates the prompt and returns immediately. It receives the
optional tool description from the active G-code operation and a deferred
write result. Repeated Tool reports do not trigger another callback.
The prompt uses `sendRealtime(CYCLE_START)` and `stop()` even if the command
that initiated the change has already finished. A workflow permits Cycle
Start in Tool independently of its normal resume policy.

### Reset and Stop

`reset()` delegates to the current session. `stop(operation)` checks the
active reservation atomically with session barrier acceptance. Without an
operation argument, `stop()` requires Tool at barrier acceptance. Stop and Reset
preempt normal command admission and let operations handle the resulting epoch
change. Session replacement, disconnect and shutdown cancel attached work and
await its termination. See [session recovery](grbl-session.md#reset-and-recovery)
and [firmware Stop](grbl-session.md#firmware-stop).

## Polling and traffic

One status poller starts after handshake, waits [200 ms](https://github.com/terjeio/ioSender/blob/50ea1cedb326a6a214f620eadba771418a6f94de/CNC%20Controls/CNC%20Controls/AppConfig.cs#L243-L261) after each completed
status write and pauses while reset owns its handshake. Alarms and uncertain
normal correlation still permit status requests. The session reader parses
reports and publishes the observations used by Controller and its clients.
A [transport lease](grbl-session.md#exclusive-transport-leases) makes poll
requests unavailable at the session and the poller continues at its normal cadence.

`traffic` is a nonblocking stream with 1,024 extra slots. The Controller
subscribes before the connection handshake and collects the remaining session
replay tail during awaited disposal. A 5,000-event history is available
through explicit `diagnosticSnapshot()` calls. Each event carries the selected
endpoint, session identity and source sequence. `trafficCursor` advances by
the source sequence distance so a gap counts the union of upstream and
Controller-stream loss. `droppedCommunicationEvents` reports source
subscriber losses across sessions separately from retention.
