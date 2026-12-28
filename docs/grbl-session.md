# GRBL transports and machine session

The machine packages in `:infrastructure` implement the GRBL communication
boundary. `machine.transport` defines the shared byte-transport contract;
`machine.transport.tcp` owns TCP I/O, and `machine.transport.serial` owns serial
I/O, configuration and discovery. The
[application connection](controller-connection.md) owns session lifetime and
[aggregates traffic](controller.md#polling-and-traffic)
from the session events documented here.

## Transport lifecycle

The `MachineTransport` contract
defines a one-shot byte connection. `TcpTransport` implements cancellable
non-blocking TCP with bounded connect/write timeouts, EOF detection and
idempotent close. `SerialTransport` uses jSerialComm with explicit port, baud,
data/stop bits, parity, flow control and DTR/RTS configuration. Non-blocking
serial reads/writes allow cancellation and bounded write deadlines. Native open
is dispatched to the I/O pool. USB disconnect notifications invalidate the
transport. `MachineTransport.isConnected` reports whether the transport is known
usable. It is not proof of controller responsiveness. Cancelling or timing out a
write preserves a usable connection but can leave a partial/uncertain write.
Actual I/O failures close it before propagating. Local argument rejection sends
no bytes. Native driver calls may delay cancellation until the driver returns.
Serial lifecycle tests use an injected native adapter. Physical ports are not
verified.

TCP and serial connection/write timeout settings are finite, positive
`kotlin.time.Duration` values. Both transports default each timeout to five
seconds.

Serial native open seeds requested DTR/RTS levels before opening and checks both
levels after opening. This never alternates levels to generate a reset pulse.
Fake-native policy tests cover ordering and failure. Physical USB line behavior
remains unverified. Native adapter semantics follow the
[jSerialComm control-line API](https://fazecast.github.io/jSerialComm/javadoc/com/fazecast/jSerialComm/SerialPort.html).

## Protocol framing

`GrblProtocol` parses acknowledgments, numeric errors/alarms, startup
banners and status reports, retaining optional/unknown fields. Incremental
CR/LF decoding bounds each response line to 4096 bytes. Normal commands are
limited to 120 printable ASCII bytes before the line feed
(`GrblProtocol.MAX_COMMAND_LENGTH`). Embedded realtime bytes are rejected.
An empty command sends a single LF. Spaces are preserved. Each line, including
a blank Terminal submission, requires its own acknowledgment.
`MachineSession` defines the application-facing connection, line acknowledgment,
real-time and status-query API. The session publishes immutable `MachineSnapshot` values via read-only
`StateFlow`. Reports include execution state, optional machine and work
positions, coordinate offset, optional and unknown fields, the observation
timestamp and explicit connection health. `ControllerStatus.executingLineNumber` exposes
the sampled `Ln` value from that report. The valid range is 0 through
10,000,000 (`GrblProtocol.MAX_LINE_NUMBER`). A missing or invalid value yields
`null`. The observation does not establish acknowledgment or completion. An
application must distinguish retained observations, stale reports and live data.

`ControllerStatus.executionState` retains the raw mode token for display, while
`ControllerStatus.state` exposes a case-insensitive `ControllerState` with a
`ControllerStateType` and an optional integer `code`. For example, `Hold:0` and
`Hold:1` have type `HOLD` and codes `0` and `1`; `Alarm:3` and `Alarm:5` have
type `ALARM` and codes `3` and `5`. The raw `executionState` retains the full
token, including suffixes that are not numeric. Unknown mode names remain
available in the raw token and map to type `UNKNOWN`.

### G-code parser state

`MachineSnapshot.parserState` contains the latest confirmed observations for
the session. The reader processes every complete `[GC:...]` information line,
including unsolicited and late reports. A pending command still collects the
line and waits for its own acknowledgment. An error does not undo observations.
Modal reports do not advance status timestamps, line timing or report sequence.

| Group | Recognized words |
| --- | --- |
| Active work coordinate system | G54–G59, G59.1–G59.3 |
| Plane | G17 XY, G18 ZX, G19 YZ |
| Program units | G20 inches, G21 millimeters |
| Distance | G90 absolute, G91 incremental |
| Feed | G93 inverse time, G94 units/minute, G95 units/revolution |

Groups start unknown. `GCodeParserState.parse` returns only the groups recognized
in a single complete report, or `null` when there are none. The session uses
`merge` to retain previous observations for missing or unrecognized groups.
Program units do not establish status report units. Clearing status at a startup
banner, alarm line, lease handover or Stop invalidation clears modal context.
Session termination clears parser state. A replacement starts independently.

The report formats follow [grblHAL Core 0d157514](https://github.com/grblHAL/core/blob/0d157514154d489cd5422518dcfec1059380ecc7/report.c#L761)
and [flexihal_nov e22aa46c](https://github.com/skasti/grblHal-core/blob/e22aa46c0839e2990cc822bd888d8df9fe0fb0a2/report.c#L699).
[ioSender de79d400](https://github.com/terjeio/ioSender/blob/de79d40036b06b7139659584e6b54530dd2bb10f/CNC%20Core/CNC%20Core/GrblViewModel.cs#L1007)
also updates parser WCS from realtime status.

### Coordinate observations

`MachineSnapshot.status` exposes the current report's positions in controller
report units. For a non-null status, the following lookups return `Double?`:

```kotlin
snapshot.wco[G54][Axis.X]
status.workPosition[Axis.X]
status.machinePosition[Axis.X]
status.workCoordinateOffset[Axis.X]
```

Each lookup reads a non-null `Coordinates` collection. An unreported system,
position or offset gives an empty collection. Missing axes and short reports
give null for the individual coordinate. A reported zero remains zero.

The session binds readings to its first valid `AXS` report, including values
received before the labels. Until then axis lookups return null. Learning
the labels leaves the observation time and report sequence unchanged.
Later mappings apply to subsequent readings. A retained WCO with different
labels cannot supply a derived position.

Direct readings take precedence. The session computes a missing
position axis by axis using `MPos = WPos + WCO`. It never carries positions
forward. The parser and the status `fields` map describe only the wire report.

`MachineSnapshot.parserState.activeWorkCoordinateSystem` holds the active WCS
(G54 through G59.3). Modal and realtime WCS observations update this selection
in receipt order. `ControllerStatus` retains the effective `workCoordinateOffset`.
A report containing both WCS and WCO applies both together. A modal change immediately drops
positions derived with the old offset and preserves the raw status fields.
An invalid explicit realtime WCS clears the selection. A newly
observed or changed WCS or diameter mode without a simultaneous WCO discards
the prior offset. A malformed offset or incompatible axis count also clears
it. Direct readings remain available. Without a compatible offset the missing
position is empty. Clearing status, including at a reset banner, or replacing
the session discards this context.

[Core 0d15751](https://github.com/grblHAL/core/blob/0d15751/report.c#L1533-L1550)
and [FlexiHAL e22aa46](https://github.com/skasti/grblHal-core/blob/e22aa46/report.c#L1350-L1366)
emit WCO and WCS conditionally. Position and offset share a report formatter.
The session relies on firmware flagging WCO for refresh when report units
change ([Core](https://github.com/grblHAL/core/blob/0d15751/settings.c#L875-L882),
[FlexiHAL](https://github.com/skasti/grblHal-core/blob/e22aa46/settings.c#L1012-L1019)).
The status stream does not independently identify a silent unit change.
Program units do not determine report units.

### Status freshness

`MachineSnapshot.isFresh()` requires a `reportedAt` timestamp from three
seconds before the current time through the current time, inclusive.
Consumers combine freshness with connection health before treating an
observation as live.

## Handshake and command acknowledgment

`GrblMachineSession` accepts finite, positive `kotlin.time.Duration` values for
`handshakeTimeout` and `statusQueryTimeout`, each defaulting to five seconds. The
handshake timeout applies to connect, reset and Stop recovery. The status query
timeout applies only to explicit `queryStatus()` calls once admitted. Connect and
reset wait up to 150 ms for their handshake condition between status requests.

`GrblMachineSession` owns one transport and one reader. It connects by requesting
status (`?`) until a report arrives within a bounded handshake deadline. It
never resets, unlocks or resumes a controller implicitly. Firmware startup-block
acknowledgments, NVS errors and alarms received during this status-only
handshake are retained as diagnostics, not correlated with commands. A reported
Alarm state can complete the connection handshake. Motion remains subject to
the controller state and application admission. Normal lines are
serialized with one acknowledgment outstanding. `CommandAcknowledgment` reports
acceptance or an error code, plus all information lines observed during that
request in receipt order. Response collection has no aggregate line or size
limit. The per-line decoder limit still applies. These lines may include
unsolicited controller notifications.

Normal lines have no acknowledgment deadline. A dwell or tool change can delay
a reply indefinitely. Transport writes remain bounded. Status reports do not
replace an outstanding `ok` or `error`. If a reply is lost, the caller can
remain blocked until cancellation, session invalidation or disconnection.
An acknowledgment is not an
operation-completion result. Real-time writes bypass normal admission and its
acknowledgment wait. Writes are serialized per bounded line/real-time byte,
without holding the write lock during the acknowledgment wait. A caller
dispatching a batch can capture the session's normal-command epoch and supply
it with every line. A reset, alarm or uncertain response invalidates that
epoch. The session checks protocol admission and the epoch while holding the
writer, before handing the line to the transport. A late acknowledgment
cannot make an old epoch valid again.
The fenced `executeLine` overload calls `onSent` after a full transport write
returns successfully and before awaiting the response. If the write fails and
may have transferred bytes, it calls `onUncertainWrite` before propagating the
failure. Admission failure and known local rejection invoke neither callback.
Each session implementation supplies these signals at its write boundary.

The correlated acknowledgment carries the status-report sequence at receipt. A
consumer can distinguish a later report even when both lines arrive in one read.

The session timestamps the first report of each valid `Ln` value with that report’s observation time. Repeated values retain the timestamp. Missing or invalid values and invalidated status observations clear it.

## Exclusive transport leases

Infrastructure consumers may acquire a `TransportLease` from the current
`MachineSession`. The byte view in `machine.transport` enforces revocation and
coordinates I/O during release. The session owns admission and handover.
Acquisition waits for the normal command exchange, writer and reader within the
caller's deadline. With those resources held,
the session checks that it is connected and synchronized, with no pending
acknowledgment, recovery or active lease. The decoder must be at a line boundary
and the existing snapshot must show [fresh](#status-freshness) Idle.
Acquisition rejects an ineligible state immediately at that check. It does not
request or wait for a status report. The handover invalidates the previous
command epoch and the published status observation.

A lease grants byte reads and writes on the same transport. The borrower
owns its exchange and restores ordinary GRBL framing. The session pauses
ordinary parsing and checks connection and lease availability together before
admitting polling, ordinary commands or realtime commands. Realtime requests
return `Unavailable` if the lease holds the stream at admission. Realtime byte
writes check availability after acquiring the writer mutex. Explicit status queries
also check availability after acquiring the status query mutex and after receiving
a report. Admitted raw reads and writes
report transport results and exceptions directly to the borrower. The session's
connection state can remain stale until ordinary I/O resumes. Use the independent
physical emergency stop in an emergency. Session disposal closes the underlying
transport, invalidates the view and cancels any running cleanup.

The acquisition timeout defaults to one second and must be finite and positive.
The borrower calls
`close()` to start returning the lease. Closing waits for started I/O and
runs the optional `cleanup` callback once, with the lease still
valid and ordinary session I/O paused. After calling `close()`, the borrower
uses the lease only inside the callback. The borrower owns any protocol-specific
cleanup, including trailing bytes, timeouts and error handling.

When the callback finishes or fails, or when no callback was supplied, the
lease revokes access, waits for remaining I/O and returns the stream. The
session resumes ordinary parsing and handles any connection loss through its
usual I/O checks. The next ordinary status report repopulates the machine
observation. `awaitReleased()` waits for handover or session disposal. It
does not report the outcome of the borrower’s protocol cleanup.

## Alarms and command correlation

Alarm presentation, transport health and ordinary command correlation are
independent. The session populates `alarmCode` from `ALARM:n` or optional
`Alarm:n` status substates. Hold and Run substates are separate. The computed
`alarm` descriptor uses the [firmware alarm categories](grbl-alarms.md#alarm-categories).
`GrblProtocol` recognizes optional `[ALARMCODE:n||description]` metadata from
an explicit `$EA` query. It supplies `alarmDescription` when available, with a
512-entry metadata cache. Catalog queries, unlock, homing and reset require
explicit requests.

A [core-critical event](grbl-alarms.md#alarm-categories) can discard
a line without acknowledgment. The session fails active/queued normal work and
sets `resetRequired`, without waiting for a late `ok` and without closing a usable
transport. Ordinary writes remain prohibited even if an unrelated acknowledgment
or a status report arrives. Unknown numeric extension alarms require the same
conservative reset boundary, without being labelled core-critical. A bare Alarm
with no known code blocks normal writes until identified or explicitly reset.

Non-critical alarms interrupt an active line and invalidate already queued lines.
A transmitted line retains its response slot: `normalCommandsSynchronized` is
false until that line's late `ok`/`error` is consumed. The same applies to a
cancellation of a transmitted line or an uncertain write. If no response arrives,
`reset()` provides an explicit recovery path.
An alarm with no outstanding line creates no response expectation. A
non-critical alarm such as homing-required (11) permits explicitly requested
`$H` through the normal API. Repeated reports of the same Alarm state do not
interrupt that request. An `ok` does not establish homing or operation completion.
For an ordinary line, local rejection or cancellation before writer admission preserves other queued work.
A correlated `error:n` rejects its line. Program and MDI dispatch stop on rejection.
The session never retries the line or sends a blank on receipt of an error.

At compatibility level 0, [grblHAL](https://github.com/grblHAL/core/blob/bf39ad25b71159b59b8ad602e3c36f0767b57b48/protocol.c#L251-L271)
and [flexihal_nov](https://github.com/skasti/grblHal-core/blob/e22aa46c0839e2990cc822bd888d8df9fe0fb0a2/protocol.c#L265-L300)
can repeat the last error without parsing subsequent G-code. If the last correlated
reply was an error, the session sends a blank line before the next G-code request
and waits for its own `ok` under the same normal-command lock. Only the requested
line invokes its transmission callbacks. An explicit blank or a `$` command
already replaces the firmware status and goes through directly. A startup
banner clears the remembered rejection.


## Reset and recovery

`reset()` (also used by `sendRealtime(SOFT_RESET)`) sends one explicit reset byte (`0x18`)
on the existing transport. The session closes normal admission, invalidates
the old epoch and settles its outstanding acknowledgment wait before queuing
the reset byte at the shared writer. It then waits under a bounded deadline
for the initialization banner and a subsequent status report. A successful
result includes the command epoch established at that boundary.
Pre-banner statuses and acknowledgments cannot restore synchronization. The
banner is the core's parser/input-buffer reset boundary. It discards old response
expectations without replay. The session never opens another transport, retries
the reset, unlocks or homes. `resetInProgress` describes this handshake separately
from `connection`. When Reset may have reached the firmware and the handshake
fails, control and status remain available on a usable transport while
ordinary work stays blocked. A known-unsent Reset keeps the old epoch retired
and leaves any outstanding ordinary response slot available to drain. An
unexpected initialization requires explicit session recovery before admitting
ordinary work.

The session polls during reset and requires an initialization banner followed
by a status report. The diagram shows a reset attempt on a usable transport.

```mermaid
sequenceDiagram
    participant App as Application
    participant Session as GRBL session
    participant Controller as GRBL controller
    App->>Session: Request explicit reset
    Note over Session: Invalidate old epoch and settle the pending ACK wait
    Session->>Controller: Send one reset byte
    loop Until synchronized or deadline
        opt Status poll is due
            Session->>Controller: Request status
        end
        opt Initialization banner arrives
            Controller-->>Session: Startup banner
        end
        Controller-->>Session: Status if reported
    end
    alt Banner followed by a status report
        Session-->>App: Reset handshake complete
    else Deadline on usable transport
        Session-->>App: Reset failed, normal work remains blocked
    end
```

A critical alarm code may remain reported after reset has exited the blocking
loop. Therefore alarm criticality is not equivalent to `resetRequired`. A
retained, known pre-reset code after a confirmed reset boundary does not itself
demand a second reset, including when a bare Alarm report precedes its substatus.
This exception ends on a non-Alarm status, a changed alarm code or an explicit
`ALARM:n` event. A subsequent alarm transition is handled as a new event, even
when it repeats the pre-reset code. New critical alarms, `ALARM:n` events with
critical/unknown codes or critical-blocking status reassert the restriction.
Absence of `$C:1` does not identify a reported alarm as retained.
`ControllerStatus.blockingCriticalEvent` exposes the
[firmware blocking flag](grbl-alarms.md#explicit-reset-boundary) when available.
`STATUS_QUERY_ALL` (`0x87`) requests these fields as a grblHAL extension.
Ordinary `?` remains available on controllers without that extension.


## Realtime control and connection loss

Status and real-time writes bypass normal admission and acknowledgment waits
when the transport is available to the ordinary protocol.
The session serializes each realtime byte and checks the connection at its
writer. For `cycleStart()`, it also checks the latest status and
command synchronization. The report must be [fresh](#status-freshness) and
show completed Hold:0, Idle or Tool. An alarm or unresolved Stop or Reset blocks
Cycle Start.

`sendRealtime()`, `feedHold()`, `cycleStart()`, [`jogCancel()`](#jogging-and-cancellation),
`reset()` and `stop()` return
`RealtimeOutcome`. `Success(status, reportSequence, epoch)` carries one
session observation at the command's completion point. Feed Hold, Cycle Start
and realtime status requests complete after the transport write. Reset and Stop complete at their
respective firmware boundaries. The status can be absent, such as when Stop
is confirmed without a subsequent report. For Feed Hold and Cycle Start, the
status can predate the write. `Unavailable` means the command is known to
be unsent. `Unconfirmed` means the write outcome or expected firmware
response could not be established. Both failure outcomes expose the original
exception through `cause` when available. Caller cancellation propagates.

The controller determines which controls it processes in each state. Critical
loops continue status/reset handling but must not be assumed to execute Feed
Hold, Cycle Start or overrides normally. No real-time error is retried.
Recoverable/local errors and cancellation preserve a usable transport and are
reported separately in `lastRealtimeFailure`. Actual I/O loss and reader/framing
failure mark the connection FAILED. A missed status response alone does not
close a usable transport. Close cancels owned coroutines.
`awaitClosed()` joins them. Parent cancellation closes the owned session.

There is no generic resynchronization guarantee from a status report, delay, empty line or
diagnostic request because ordinary responses have no request IDs. In a connected
session an unowned `error:n` requires explicit reset. An unowned `ok` stays in
the traffic log only. It neither changes the command epoch nor clears any
recovery requirement. A pending line, including an abandoned one, still owns
the next ordinary response.

This allows a program to continue after Cycle Start when a legacy grblHAL
filesystem macro emits extra successful replies. The
[legacy plugin's EOF handler](https://github.com/skasti/grblHal-Plugin_SD_card/blob/fa60b71756cc44fb0b59739263472513418f6298/macros.c#L111-L157)
can report success for an inner file while the outer macro is still running.
If a line is pending, an early `ok` is indistinguishable from its real reply.
Dispatch can advance early and later errors can be attributed to the wrong
line. Ignoring surplus replies cannot restore that correlation. See
[grblHAL alarm protocol](grbl-alarms.md) for categories, recovery considerations,
pinned source findings and simulator versus in-memory verification coverage.

## Jogging and cancellation

`jog(JogRequest(...))` submits one relative single-axis move with a signed
distance and positive feed, for example `$J=G91 X-0.25 F100`. The session
sends both numbers unchanged. The active parser mode at execution determines
linear units (G20 inches or G21 millimetres), independently of DRO settings.
The caller chooses from the active firmware axes. The request represents
[grblHAL axis words](https://github.com/grblHAL/core/blob/bf39ad25/nuts_bolts.h)
X, Y, Z, A, B, C, U, V and W. Rotary distances stay in degrees. Under G20
the parser still scales F by 25.4 even for rotary jogs
([upstream](https://github.com/grblHAL/core/blob/bf39ad25/gcode.c#L2485),
[FlexiHAL](https://github.com/skasti/grblHal-core/blob/e22aa46c/gcode.c#L1742)).
Changing from G21 to G20 multiplies requested linear travel and feed by 25.4
for the same numbers, including when a program changes modes.
See [grblHAL](https://github.com/grblHAL/core/blob/bf39ad25/gcode.c#L1386)
and [FlexiHAL](https://github.com/skasti/grblHal-core/blob/e22aa46c/gcode.c#L823).
The ordinary line acknowledgment reports acceptance or rejection. Motion can
continue after `ok`. The caller owns input policy, exclusive use of the
session for the gesture and the decision to request another bounded move.

`jogCancel()` and `sendRealtime(JOG_CANCEL)` share one path. The session
rejects a stale expected epoch or unavailable transport before invalidating
queued jogs and cancelling the pending jog request. It sends a single
`0x85` through the shared writer without waiting for the jog line's reply.
The byte has no ordinary acknowledgment. Callers should only cancel their
own jogging because firmware can [discard unread input](research/manual-jog-cancellation.md#firmware-evidence).

An unsuccessful cancel write returns its realtime outcome directly. After
a successful write the session requests status once and waits up to
`confirmationTimeout` (default 600 ms), including that request. Regular
polling can supply subsequent reports. A direct session call to
`sendRealtime(JOG_CANCEL)` uses the default.

| Observation | Result |
| --- | --- |
| A report newer than the cancel write snapshot shows a state other than Jog | `Success` with that observation |
| At timeout the report sequence is unchanged since entry and the initial state was outside Jog | `Success` with the initial snapshot |
| The wait expires in any other case | `Unconfirmed` |

**Cancellation and ordinary command correlation are independent.** For
example, Idle can satisfy the cancel wait while a transmitted jog still
owes a reply. In that case `normalCommandsSynchronized` remains false.
A late `ok` or `error` can clear the pending slot without another status
report. If the reply never arrives, the existing [explicit reset](#reset-and-recovery)
is available. The session sends no recovery probe and never resets or
replays motion automatically.

`Success` alone cannot establish physical standstill or eligibility for a
new move. Check current machine state and [command correlation](#alarms-and-command-correlation)
when admitting work. For example, Alarm is outside Jog but blocks motion.

## Manual tool changes

The session reports `Tool` as a typed state. The realtime command
`TOOL_ACK` (0xA3) acknowledges
the sender's awareness of a tool change and leaves the pending line's response
slot intact. [Controller](controller.md#manual-tool-changes) owns transition
detection and acknowledgment timing. The controller can keep reporting Tool
after acknowledgment or Cycle Start.

[Core 0d157514](https://github.com/grblHAL/core/blob/0d157514154d489cd5422518dcfec1059380ecc7/stream.c#L173-L215)
and [FlexiHAL e22aa46c](https://github.com/skasti/grblHal-core/blob/e22aa46c0839e2990cc822bd888d8df9fe0fb0a2/stream.c#L124-L159)
save buffered input on acknowledgment. Never replay that line.

## Firmware Stop

`stop()` uses grblHAL's experimental Ctrl+Y (`0x19`). The attempt requires
identified grblHAL and a [fresh](#status-freshness) Idle, Run, Hold, Tool or Door
report. The session installs its command barrier before waiting for the
writer. Unsent requests from the old epoch cannot write once the writer
becomes available. A known unsent rejection reports an unavailable Stop.
An ambiguous write or missing confirmation keeps ordinary dispatch restricted
on that session.

At grblHAL Core revision `a53a16a`, the realtime byte handler clears the
input line and cancels buffered input. The foreground Stop handler sets
`sys.cancel`, stops active stepping where applicable, clears the planner
and initializes the parser, then stops spindle and coolant. The command
loop suppresses the old reply on `ABORTED` before it returns to normal line
processing. A reply already emitted can still arrive before confirmation.
The ordered transport stream and a Stop confirmation therefore provide a
boundary for the previous command slot.

A `[MSG:Stop]` received during the session's own transmitted Stop attempt
confirms that boundary. The next status provides the actual machine state. Missing status leaves the
machine observation unavailable until a new report.
Ordinary dispatch can reopen without Reset, subject to the session's
remaining alarm and readiness checks. Outside a pending Stop, the same text
is ordinary information. Firmware feedback can be absent in blocking alarm
paths, and firmware Stop cannot cancel homing. A status report alone leaves
Stop unconfirmed. Explicit Reset is available when correlation cannot be
established. Session replacement creates a fresh connection handshake;
it does not certify old work or provide a restart cursor.

The simulator exercises the ordinary dwell interruption and subsequent
command on ordered TCP. Physical controller and driver behavior require
hardware verification.

- [grblHAL Core command interception](https://github.com/grblHAL/core/blob/a53a16a4d756f12a27006152ba3a99b5ec46b2c7/protocol.c#L855-L866)
- [grblHAL Core Stop handler and status ordering](https://github.com/grblHAL/core/blob/a53a16a4d756f12a27006152ba3a99b5ec46b2c7/protocol.c#L554-L613)
- [grblHAL Core pending reply suppression](https://github.com/grblHAL/core/blob/a53a16a4d756f12a27006152ba3a99b5ec46b2c7/protocol.c#L271-L288)
- [grblHAL Core reset initialization and banner](https://github.com/grblHAL/core/blob/a53a16a4d756f12a27006152ba3a99b5ec46b2c7/grbllib.c#L482-L501)

## Firmware information

`MachineSession.firmwareInfo` is the current session's recognized build
information. Each read returns a snapshot without performing I/O. The session
passes incoming information lines to `machine.firmware`, which parses the
recognized tags and updates the observations. This also applies when there
is no outstanding command. A command failure leaves observed values available,
and late information lines continue to update them.
The [configured post-connect query](controller-connection.md#post-connect-policy-and-connection-drafts)
and queries from Terminal send `$I` or `$I+` as ordinary line commands.

Before any firmware fields are observed, `firmwareInfo` is `NotQueried` with
null name, version, plugins and auxiliary I/O counts, and empty options and
axes collections. A `Report` contains the fields observed so far. Each valid
`PLUGIN` record updates the entry for that name. The plugin list stays unknown
until a usable entry arrives.
The session retains these observations through soft reset and startup banners.
Session termination clears them.

The session also observes work coordinate records from the ordinary `$#`
parameter query or unsolicited information lines. Each valid record from
`[G54:...]` through `[G59.3:...]` replaces only that system's entry in
`MachineSnapshot.wco`. Index it by `WorkCoordinateSystem` to read stored
coordinates in report units. An optional rotation angle is separate from the axis values
and is ignored. Empty, malformed or non-finite values leave observations intact.

The session registers only the system code with the firmware information
collector. `FirmwareInfo.supportedWCOs` is null until the first valid record.
It lists distinct observed codes in first-seen order and may be
incomplete. Both observations survive soft reset and clear on session termination.

These stored offsets do not select a WCS or update positions. Effective
`WCO` in realtime status also accounts for G92 and tool length compensation,
so even a later record for the active system cannot replace or restore it.

`options` is a set of `FirmwareOption` values. An `OptionKey` identifies an
option by its source tag and the applicable field index or code. An
`OptFlag` uses the flag code in field 0 of `OPT`, an `OptField` uses its
position in `OPT`, and a `NewOpt` uses the code in `NEWOPT`. For example,
`OptionKey.VariableSpindleRPM` identifies `OptFlag("V")`. Descriptions are
display metadata. Options with unrecognized codes are included. Flag
characters in `OPT` and standalone `NEWOPT` tokens have the Boolean value
`true`. A `NEWOPT` assignment such as `TMC=2209` has the string value `"2209"`
under `NewOpt("TMC")`.

`FirmwareInfo.enabled(key)` checks for a Boolean `true` value. The Kotlin
extension `FirmwareInfo.option<T>(key)` returns the observed value as `T`,
or `null` when the key is missing or its value has a different type.

Known `NEWOPT` codes carry display descriptions. The catalog includes
`ENUMS`, `RT+`, `HOME`, `ES`, `EXPR`, `ATC`, `SED`, `ETH`, `SD`, `FS` and `YM`.
Their keys depend on the code and have no list index. Automatic tool changer
reports use Boolean values. Both `ATC` and `ATC=1` map to `true`, while `ATC=0`
maps to `false`. A missing `ATC` leaves the option absent.
[FlexiHAL `e22aa46c`](https://github.com/skasti/grblHal-core/blob/e22aa46c0839e2990cc822bd888d8df9fe0fb0a2/report.c#L960-L1008)
· [grblHAL Core `977ba560`](https://github.com/grblHAL/core/blob/977ba560ee0742a86615e58f0330b19a3f828f00/report.c#L1086-L1093)
· [Networking plugin `0b650729`](https://github.com/grblHAL/Plugin_networking/blob/0b6507295a67c456f906d5b7d2bc3cde4a2815c5/networking.c#L295-L301)
· [SD card plugin `80087b68`](https://github.com/grblHAL/Plugin_SD_card/blob/80087b688fd06c7dfdd8f79b07cbc35ae9bb68fa/sdcard.c#L772-L780)

The numeric `OPT` fields provide `Int` values for `OptionKey.PlannerBufferSize`
in motion blocks and `OptionKey.RxBufferSize` in bytes. Extended grblHAL
reports can also supply `OptionKey.AxisCount` and `OptionKey.ToolCount`.
Each numeric option retains its last valid value when a reply omits it or
reports an invalid value. Each `OPT` replaces the previous `OPT` flags, and
each `NEWOPT` replaces the previous `NEWOPT` entries. The same code can appear
under both sources with its own value.
[grblHAL Core `977ba560`](https://github.com/grblHAL/core/blob/977ba560ee0742a86615e58f0330b19a3f828f00/report.c#L929-L1032)
· [FlexiHAL `e22aa46c`](https://github.com/skasti/grblHal-core/blob/e22aa46c0839e2990cc822bd888d8df9fe0fb0a2/report.c#L858-L960)

`axes` holds the letters from `AXS` as a list in report order when the
supplied count matches the letters. `reportedAxes` retains each zero-based
slot and label, including unknown words whose `axis` is null. The protocol
`Axis` enum defines valid words for jogging and coordinate commands.
The [coordinate collections](#coordinate-observations) also accept a
`ReportedAxis` for presentation, including unknown labels. Its label must
match the recorded slot. For XYZBA, B
uses index 3 and A uses index 4 regardless of enum order.

`auxIO` is `null` until a valid `AUX IO`
record supplies four non-negative integers. The `AuxIO` fields follow
the report order of `digitalInputs`, `digitalOutputs`, `analogInputs` and
`analogOutputs`. An invalid record preserves the last valid counts.
[grblHAL Core `977ba560`](https://github.com/grblHAL/core/blob/977ba560ee0742a86615e58f0330b19a3f828f00/report.c#L1187-L1203)
· [FlexiHAL `e22aa46c`](https://github.com/skasti/grblHal-core/blob/e22aa46c0839e2990cc822bd888d8df9fe0fb0a2/report.c#L1098-L1109)

Both [grblHAL Core at `977ba560`](https://github.com/grblHAL/core/blob/977ba560ee0742a86615e58f0330b19a3f828f00/report.c#L910-L923)
and the [FlexiHAL fork at `e22aa46c`](https://github.com/skasti/grblHal-core/blob/e22aa46c0839e2990cc822bd888d8df9fe0fb0a2/report.c#L839-L852)
include an operator-defined build string after the version delimiter. With
`COMPATIBILITY_LEVEL == 0`, both provide extended output for ordinary `$I`.
Their extended replies emit `NEWOPT` and invoke plugin report hooks. The
[2024 SD plugin at `80087b68`](https://github.com/grblHAL/Plugin_SD_card/blob/80087b688fd06c7dfdd8f79b07cbc35ae9bb68fa/sdcard.c#L770)
and the [FS stream plugin at `5f269327`](https://github.com/grblHAL/Plugin_SD_card/blob/5f269327179404a2293a0a8d5e25998b9a68877e/fs_stream.c#L855)
illustrate plugin names with and without spaces.

## Machine settings

`MachineSettings` exposes a stable, read-only `StateFlow<MachineSetting>`
per numeric ID. Collect `settings[110]` for changes or read its current
`MachineSetting` through `settings[110].value`. Before the first report,
the flow holds the requested ID with unknown fields. Equal reports and
updates to other IDs do not trigger a new emission. A slow collector
can skip intermediate values.

`settings.snapshot()` returns an immutable map of reported settings.
Looking up an ID does not mark it as reported. Clearing the observations
returns existing flows to unknown and empties subsequent snapshots.

The value parser accepts a single `$<id>=<value>` line from a settings list
(`$$` or `$+`) or an individual read. The ID consists of ASCII digits and
must fit a nonnegative Kotlin `Int`. Unknown IDs are accepted. The parser
preserves everything after the first equals sign, including whitespace,
further equals signs and numeric formatting. An empty string, `"0"` and
`"N/A"` are distinct reported strings. A null field means unknown.
Value reports supply neither `MachineSetting.name` nor `MachineSetting.description`.

Each valid report replaces the value for its ID. Malformed records and
unrelated lines leave observations intact. Updates and clearing the
collection leave earlier snapshots unchanged.

`MachineSession.machineSettings` is stable for the lifetime of a session.
Reading, collecting and taking snapshots perform no I/O. On termination,
existing flows return to unknown. A replacement session has independent
flows, so collectors of the old session cannot see the new machine's values.
The session observes incoming information lines as they arrive, including
Terminal replies and unsolicited reports. A report remains part of the
normal command response. Interleaved status reports and the final `ok` or
`error` retain their usual roles. A partial or rejected query keeps any
values already observed and leaves unreported IDs unchanged.

An outgoing assignment and its acknowledgment do not establish the stored
value. Use an ordinary setting read to refresh it. Observations survive
soft reset and startup banners on the same connection. They represent the
last reported values and can be stale. Session termination clears the
collection, and each replacement session starts empty.

### Setting metadata

`$ES` enumerates machine-readable settings. Extended build information
advertises enumeration through `NEWOPT:ENUMS` (`OptionKey.EnumerationCommands`).
The session observes incoming records regardless of whether it has seen
the capability. Looking up a setting does not send `$ES`.

Both pinned builds emit the same layout. See grblHAL Core `23bf875`
([command](https://github.com/grblHAL/core/blob/23bf87570365a8daa33a735a98d42808a3266dbb/system.c#L1032),
[capability](https://github.com/grblHAL/core/blob/23bf87570365a8daa33a735a98d42808a3266dbb/report.c#L1014-L1032),
[record](https://github.com/grblHAL/core/blob/23bf87570365a8daa33a735a98d42808a3266dbb/report.c#L1832-L1859))
and FlexiHAL `e22aa46`
([command](https://github.com/skasti/grblHal-core/blob/e22aa46c0839e2990cc822bd888d8df9fe0fb0a2/system.c#L916),
[capability](https://github.com/skasti/grblHal-core/blob/e22aa46c0839e2990cc822bd888d8df9fe0fb0a2/report.c#L943-L960),
[record](https://github.com/skasti/grblHal-core/blob/e22aa46c0839e2990cc822bd888d8df9fe0fb0a2/report.c#L1652-L1679)).

```text
[SETTING:id|group|name|unit|type|format|min|max|reboot_required|allow_null]
```

The ID selects the same flow as a value report. A valid metadata record
replaces `MachineSetting.name` and `MachineSetting.metadata` together.
The value and description are independent. A subsequent value report
preserves the metadata. The first record of either kind creates a snapshot
entry even if the other kind has never arrived.

| Field | Interpretation |
| --- | --- |
| `group` | Numeric `groupId` |
| `unit`, `format`, `min`, `max` | Original text in `unit`, `format`, `minValue` and `maxValue`, including list choices and numeric precision |
| `type` | Numeric `dataTypeCode` preserved even when `dataType` is unknown |
| `reboot_required`, `allow_null` | Nullable `rebootRequired` and `allowNull` flags, with 0 for false and 1 for true |

The external codes 0–9 represent Boolean, bitfield, extended bitfield,
radio buttons, axis mask, integer, decimal, string, password and IPv4.
Firmware exposes internal 8- and 16-bit integers as code 5. See
[Core types](https://github.com/grblHAL/core/blob/23bf87570365a8daa33a735a98d42808a3266dbb/settings.h#L1016-L1029) and
[conversion](https://github.com/grblHAL/core/blob/23bf87570365a8daa33a735a98d42808a3266dbb/settings.c#L3363-L3377), and
[FlexiHAL types](https://github.com/skasti/grblHal-core/blob/e22aa46c0839e2990cc822bd888d8df9fe0fb0a2/settings.h#L912-L925) and
[conversion](https://github.com/skasti/grblHal-core/blob/e22aa46c0839e2990cc822bd888d8df9fe0fb0a2/settings.c#L2705-L2719).

The parser requires the first eight positions, accepts either or both
trailing flags as empty, and permits omission from the end as in
[ioSender](https://github.com/terjeio/ioSender/blob/de79d40036b06b7139659584e6b54530dd2bb10f/CNC%20Core/CNC%20Core/Grbl.cs#L2901-L2917).
Empty metadata fields are unknown. Extra trailing fields are ignored.
Invalid framing, IDs, nonempty group or type codes outside the nonnegative
decimal Int range, or invalid flags discard the record without changing
observations. Human-readable and CSV listings are outside this parser.

### Setting descriptions

`$SED=<id>` requests help text for one setting. Extended build information
advertises the command through `NEWOPT:SED` (`OptionKey.SettingDescriptions`).
The session passively collects `[SETTINGDESCR:<id>|<text>]` information
lines. Neither a lookup nor collection of a flow sends a request.

The reported ID selects the flow, even for unsolicited records or when
the value and metadata have yet to arrive. The first pipe separates the
ID from the text. Only the final closing bracket is framing. Literal
`\n` sequences become line feeds, including any paragraph break before
the firmware's hard reset note. All other text is preserved. The original
line remains intact in the command response.

A valid record replaces only `MachineSetting.description`. An empty payload
sets it to null. Malformed records and acknowledgments without a record
leave observations unchanged. Both builds can acknowledge a request for
a hidden or missing setting without sending a description.

- grblHAL Core `23bf875` registers the [command](https://github.com/grblHAL/core/blob/23bf87570365a8daa33a735a98d42808a3266dbb/system.c#L978)
  and advertises [SED](https://github.com/grblHAL/core/blob/23bf87570365a8daa33a735a98d42808a3266dbb/report.c#L1093).
  See [response framing](https://github.com/grblHAL/core/blob/23bf87570365a8daa33a735a98d42808a3266dbb/report.c#L2097-L2120) and the
  [escaped reset note](https://github.com/grblHAL/core/blob/23bf87570365a8daa33a735a98d42808a3266dbb/settings.h#L43).
- FlexiHAL `e22aa46` can omit both the [command](https://github.com/skasti/grblHal-core/blob/e22aa46c0839e2990cc822bd888d8df9fe0fb0a2/system.c#L851-L853)
  and [SED flag](https://github.com/skasti/grblHal-core/blob/e22aa46c0839e2990cc822bd888d8df9fe0fb0a2/report.c#L1006-L1008) with `NO_SETTINGS_DESCRIPTIONS`.
  See [response framing](https://github.com/skasti/grblHal-core/blob/e22aa46c0839e2990cc822bd888d8df9fe0fb0a2/report.c#L1922-L1948) and the
  [escaped reset note](https://github.com/skasti/grblHal-core/blob/e22aa46c0839e2990cc822bd888d8df9fe0fb0a2/settings.h#L42).

## Controller compatibility requirements

grblHAL is the primary target. Other GRBL-compatible firmware can use the
protocol where compatible. Detect or explicitly configure optional extensions
before offering their features. Availability varies by firmware build, driver
and plugins. Examples include axis and coordinate-system support, tool tables,
G65 macros and expressions, controller storage, tool changes, probing, tool
setters and optional report fields.

Capability-specific interpretation and streaming are planned. Richer machine models
may expose feed/spindle and overrides,
tool selection, homing and probe state where the controller reports them.
The controller remains authoritative. Preserve optional or unknown fields,
and represent unavailable or stale values explicitly.

## Communication events

`MachineSession.communication` is a read-only `Flow<CommunicationEvent>`
observed at the existing coordinated session I/O boundary. No observer reads the
transport or owns acknowledgments. The reader retains each original nonempty
decoded line alongside the parsed category: status, acknowledgment, error, alarm,
startup or information (including unknown extensions). Normal TX retains its
exact encoded line including LF. Realtime/status bytes are rendered as printable
ASCII or `0xNN`. Each event has a session-local sequence and `Instant` timestamp.

TX `ATTEMPTED` means handoff to the transport, never delivery, acknowledgment or
motion completion. A failed handoff emits a related event referencing the attempt:
`LOCAL_REJECTION` guarantees no bytes were sent under the transport contract.
`UNCERTAIN` covers cancellation, timeout and I/O failure, including possible
partial writes. Session validation/admission rejection has no TX event. A write
that returns normally remains an attempt observation. Normal `ok`/`error` remains
a separate RX event owned by the existing session correlation logic.

The session retains a bounded replay buffer (256 events by default) backed by
`MutableSharedFlow` with `DROP_OLDEST` and non-suspending `tryEmit` publication.
A stalled subscriber cannot cause the latest event to be rejected for responsive
subscribers. Each subscriber resumes with the recent tail. Sequence gaps show
which observations it missed. `recentCommunication` exposes a read-only snapshot
of that bounded tail without subscribing or changing controller state.

`droppedCommunicationEvents` counts each source event evicted before handoff to
at least one active subscriber once, even if several subscribers missed it. It
is updated at publication, including the last overflow before traffic stops.
Subscriber resumption is not required. One next-sequence cursor per active
subscription supplies this information because `DROP_OLDEST` always accepts
`tryEmit`. Cursor registration/removal and advancement share the short publication
lock. Subscriber code runs outside cursor bookkeeping. A value taken from the
backing flow but evicted before cursor advancement is skipped rather than handed
out after being counted as lost. Collection uses the supported `flow` builder,
not inheritance from the unstable `SharedFlow` interface. No rejected-delivery
queue, per-subscriber event buffer or transport reader is introduced.

The aggregate drop count may include losses seen only by a different subscriber. Replay eviction without subscribers and ordinary
history retention are not subscriber overflow. Observation never changes
controller state, normal admission, status parsing, priorities or alarm handling.

## References

- [grblHAL core](https://github.com/grblHAL/core)
- [grblHAL documentation](https://www.grblhal.org/)
- [jSerialComm](https://github.com/Fazecast/jSerialComm)
