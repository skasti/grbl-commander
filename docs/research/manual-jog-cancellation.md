# Manual jog cancellation evidence

Research for [#157](https://github.com/skasti/grbl-commander/issues/157) in
the [Manual Mode epic](https://github.com/skasti/grbl-commander/issues/153).
This is a design investigation, not an implemented jog-stop contract.

## Firmware evidence

- Both [standard grblHAL at bf39ad25](https://github.com/grblHAL/core/blob/bf39ad25b71159b59b8ad602e3c36f0767b57b48/protocol.c#L907-L918)
  and the [target FlexiHAL core fork at e22aa46](https://github.com/skasti/grblHal-core/blob/e22aa46c0839e2990cc822bd888d8df9fe0fb0a2/protocol.c#L911-L921)
  discard unread input on jog cancel. The standard core also clears
  the current line and disables admission of pending jog motion; the fork's
  handler resets the character counter. Neither handler produces a jog-cancel
  acknowledgment.
- Normal line parsing and reporting are distinct from real-time byte
  handling. If cancellation discards a submitted jog line before it reaches
  ordinary line dispatch, there is no line result to wait for. If parsing or
  execution reached reporting, the ordinary result can already be queued or
  in flight. An ordinary result pertains to the jog line, not the cancel byte.
- The session serializes ordinary lines with one acknowledgment outstanding.
  A line whose reply may be missing or late cannot be bypassed safely by
  writing a successor and treating its first reply as the successor's.
  See the [session acknowledgment and recovery contracts](../grbl-session.md).

## Driver and planner distinctions

The referenced upstream STM32F4xx [UART](https://github.com/grblHAL/STM32F4xx/blob/f5173a501a1012ef94079b80a000ba4bf9dcff49/Src/serial.c#L573-L580)
and [USB CDC](https://github.com/grblHAL/STM32F4xx/blob/f5173a501a1012ef94079b80a000ba4bf9dcff49/Src/usb_serial.c#L65-L73)
implement receive cancellation by throwing away the unread RX ring and
inserting an internal `ASCII_CAN` marker. The comparable
[Telnet receive path](https://github.com/grblHAL/Plugin_networking/blob/b597a7b85054e4df958a5a27258b3c3e5f9e6009/telnetd.c#L129-L139)
and the [repository-pinned simulator driver](https://github.com/grblHAL/Simulator/blob/69ca5198e1697c026049ee74c7d6a124f6d34846/src/serial.c#L71-L82)
follow this pattern. These are examples of receive behavior, not evidence of
which driver/plugin builds the physical board is running. Canceling the receive
ring is not flushing the output queue, nor does it prove a particular line was
or was not consumed.

In the pinned [standard](https://github.com/grblHAL/core/blob/bf39ad25b71159b59b8ad602e3c36f0767b57b48/protocol.c#L210-L241)
and [FlexiHAL](https://github.com/skasti/grblHal-core/blob/e22aa46c0839e2990cc822bd888d8df9fe0fb0a2/protocol.c#L229-L259)
loops, the internal marker clears partial parser state and requests motion cancel
only in Jog. The jog state machine requests deceleration, and at cycle completion
clears the jog planner/stepper state and synchronizes position
([standard, deceleration](https://github.com/grblHAL/core/blob/bf39ad25b71159b59b8ad602e3c36f0767b57b48/state_machine.c#L447-L463),
[standard, completion](https://github.com/grblHAL/core/blob/bf39ad25b71159b59b8ad602e3c36f0767b57b48/state_machine.c#L489-L507),
[FlexiHAL, deceleration](https://github.com/skasti/grblHal-core/blob/e22aa46c0839e2990cc822bd888d8df9fe0fb0a2/state_machine.c#L423-L439),
[FlexiHAL, completion](https://github.com/skasti/grblHal-core/blob/e22aa46c0839e2990cc822bd888d8df9fe0fb0a2/state_machine.c#L467-L481)).
Some build paths also set the motion-cancel flag directly while in Jog. The marker
is not an on-wire response; the host must not send an ASCII CAN as a substitute.
A successful write does not certify deceleration, queue contents or physical stop.

[ioSender's keyboard release](https://github.com/terjeio/ioSender/blob/de79d40036b06b7139659584e6b54530dd2bb10f/CNC%20Controls/CNC%20Controls/JogBaseControl.xaml.cs#L202-L210)
waits for the local outgoing count before writing jog cancel for continuous
jogging. Its [jog controls](https://github.com/terjeio/ioSender/blob/de79d40036b06b7139659584e6b54530dd2bb10f/CNC%20Controls/CNC%20Controls/JogBaseControl.xaml.cs#L505-L570)
use dedicated jog commands and a dedicated cancel. Waiting for local output does
not prove that firmware consumed a line or emitted a matching reply. This sender
policy is not a command-correlation barrier for GRBL Commander.

## Ordering constraints

| When the operator asks to stop | What the host can establish | Consequence for the next ordinary line |
| --- | --- | --- |
| Before the jog gets the writer | If the stop barrier wins admission and no earlier jog motion is owned, that jog cannot have reached firmware. | Retire that input. No cancel byte or response tombstone is needed just for a known-unsent jog. |
| After admission while the line write is in progress | The session writer must finish or fail the bounded write before the cancel byte can be handed off. Local write completion is not firmware consumption. | Retire further requests immediately; treat a possibly transmitted line as in flight and preserve its response slot. |
| Jog transmitted, waiting for its reply | Cancellation can remove unread command bytes, suppressing a reply that would otherwise be due. A result already emitted can still arrive. | Keep one abandoned response slot; a late ordinary result can drain it, but neither Idle nor a timeout can. |
| Reply consumed, motion still pending | The old line's response slot is already closed; its reply does not establish motion completion. | After a successful cancel write, retain motion admission until an eligible fresh, later controller observation. No reset solely for response correlation. |
| An unrelated operation owns the session, or an old stop arrives after session replacement | Jog cancel can discard ordinary unread input even when no Jog is observed. | Reject stale/unowned cancellation; do not use a globally available raw jog-cancel action. Never cancel the replacement session for the old gesture. |

Observation and response ordering are separate. Two plausible histories can
both produce an Idle report: a discarded line with no reply, and an accepted
line with an old reply delayed to the host. An Idle report, a quiet interval,
repeat status requests, or an immediate blank/ordinary query cannot distinguish
those histories. Sending a successor before resolving the old slot risks
matching its waiter to a late old result.

## Proposed MVP contract (requires maintainer agreement)

The sequence below illustrates the in-flight case in the proposed contract:
Jog Stop races an ordinary reply that may arrive late or not at all. It shows
one possible ordering; status reports and the old reply can arrive in a
different order. The known-unsent case is covered in the table above.

```mermaid
sequenceDiagram
    actor O as Operator
    participant C as Controller
    participant S as MachineSession
    participant F as grblHAL

    O->>C: Request one jog step
    C->>C: Reserve the jog operation
    C->>S: Submit jog line
    S->>F: Write jog line
    Note over S,F: The jog reply is still unaccounted for
    O->>C: Jog Stop
    C->>C: Stop accepting jog input
    C->>S: Fence ordinary commands
    Note over S: Keep the old reply slot reserved
    S->>F: Send jog cancel through the shared writer
    F-->>S: Status may report Idle
    Note over S: Idle alone does not drain the old reply slot
    alt The old jog result arrives
        F-->>S: Old ok or error, not a cancel acknowledgment
        S->>S: Drain the old reply slot without replay
        F-->>S: Fresh eligible status after cancel and old result
        S-->>C: Reply and status boundaries are clear
        C->>C: Release the reservation
    else No old jog result to drain
        S-->>C: Recovery unconfirmed, ordinary writes stay blocked
        O->>C: Explicit Reset
        C->>S: Start the existing reset recovery
        S->>F: Send Reset
        F-->>S: Startup banner and following status
        S-->>C: Resume normal admission after recovery checks
    end
```

1. **Fence input immediately.** Core stops accepting ticks and retains the
   current jog reservation; the session checks the owner/epoch and installs
   a normal-command barrier before waiting for its shared writer. A known-unsent
   first jog does not require a controller cancel. Never bypass the shared
   writer, install a second transport reader, or cancel unrelated work.
2. **Keep the ordinary response slot.** If a jog may have transmitted and has
   no correlated result, invalidate queued epoch-bound work and abandon that
   line via the existing response-tombstone mechanism. Keep the realtime
   status path usable. A matching old `ok` or `error:n` may drain the slot; it
   must not finish the stopped operation or authorize replay. The stop barrier
   remains in place while the cancel write and post-cancel state observation
   are still unresolved, even if the old result drains quickly.
3. **Separate write, readiness and recovery.** Send the identified firmware's
   dedicated jog-cancel byte through the shared writer once. Record whether the
   write was unavailable, completed, or uncertain; do not label the write as
   a verified machine stop. Require a fresh eligible non-motion observation
   (normally Idle), newer than the cancel boundary and any old result used to
   drain the slot, before releasing the reservation back to normal admission.
   An alarm, lost transport, epoch replacement, or stale/missing status does
   not make an eligible boundary. A status sequence is a host observation
   fence, not a request ID or proof of physical stop. Poll after the cancel
   write; do not count a cached Idle or a report known to precede the stop.
   Status responses can be unscheduled or already in flight, so that poll is
   not an acknowledgment of the cancel.
4. **Do not auto-reset or invent an acknowledgment.** If the old result never
   drains, report cancellation/recovery as unconfirmed and keep normal writes
   blocked. Explicit Reset uses the existing startup-banner-plus-following-
   status barrier; no silent reset, unlock, home, or replay. A known-unsent
   cancel must not pretend to have acted on earlier owned motion. A session
   replacement requires its own handshake and never certifies the old motion.

This can reuse the existing pending slot, abandonment, writer serialization,
epoch/operation ownership, status observation, and explicit reset mechanisms.
One scoped jog-stop barrier is the missing integration; a generic realtime
bypass or new command queue is not required. See the pinned
[session writer and admission](https://github.com/skasti/grbl-commander/blob/e9cff90bb2acd5d0850c37b887a0c9be681b68c4/infrastructure/src/main/kotlin/no/grblcommander/machine/session/GrblMachineSession.kt#L146-L201)
and [acknowledgment and abandonment](https://github.com/skasti/grbl-commander/blob/e9cff90bb2acd5d0850c37b887a0c9be681b68c4/infrastructure/src/main/kotlin/no/grblcommander/machine/session/GrblMachineSession.kt#L779-L824)
paths. Existing firmware Stop has its own `[MSG:Stop]` confirmation and
effects. Do not infer that marker for jog cancel or substitute general Stop
for it.

## Verification status and next tests

This investigation inspected source and existing tests. It did not run
the simulator, controlled transport suite, or a physical machine. The checked-in
[simulator Stop case](https://github.com/skasti/grbl-commander/blob/e9cff90bb2acd5d0850c37b887a0c9be681b68c4/infrastructure/src/simulatorTest/kotlin/no/grblcommander/machine/GrblHalSimulatorTest.kt#L218)
exercises general Stop, not jog cancellation. The checked-in
[session tests](https://github.com/skasti/grbl-commander/blob/e9cff90bb2acd5d0850c37b887a0c9be681b68c4/infrastructure/src/test/kotlin/no/grblcommander/machine/session/GrblMachineSessionTest.kt#L361-L418)
cover queued cancellation and response draining, not the combined jog-stop barrier.

- Controlled transport in [#159](https://github.com/skasti/grbl-commander/issues/159):
  hold the writer, cancel before/after admission, and model a permanently lost
  result and late old results on both sides of the cancel write. Assert that
  an Idle report without a drained slot never opens ordinary admission, a new
  ordinary request never consumes an old result, and that reset/session
  replacement retire the old epoch without replay. Cover write rejection,
  uncertain write, and a temporarily blocked/slow writer.
- Simulator: confirm the post-acknowledgment case over loopback and add a
  deterministic transport fixture for the lost-reply case; do not rely on
  racing two writes over loopback to produce the early cancellation window.
- Physical verification in [#164](https://github.com/skasti/grbl-commander/issues/164):
  confirm the actual FlexiHAL build, active transport and testable stop boundary
  under the repository's [hardware verification strategy](../testing.md#verification-strategy).
  The simulator cannot establish transport-specific behavior or physical
  deceleration. The UI is not an emergency-stop system.
