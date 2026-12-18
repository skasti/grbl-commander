# Manual jog cancellation evidence

Research for [#157](https://github.com/skasti/grbl-commander/issues/157) in
the [Manual Mode epic](https://github.com/skasti/grbl-commander/issues/153).
This is the agreed MVP design for jog stop. It does not implement jog stop or
establish a verified reset-free recovery exchange.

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

## Agreed MVP contract

The Controller-side jog handler owns gesture policy, direction, and queued
input. MachineSession owns the jog line, jog-cancel byte, command admission,
and response correlation. Cancel is not a second ordinary command.

```mermaid
sequenceDiagram
    actor O as Operator
    participant C as Controller jog handler
    participant S as MachineSession
    participant F as grblHAL

    O->>C: Request jog
    C->>S: Submit jog line with session reservation
    S->>F: Write jog line
    O->>C: Jog Stop
    C->>C: Stop accepting jog input and discard queued ticks
    C->>S: Cancel the owned jog
    S->>S: Fence ordinary admission and keep the old reply slot
    S->>F: Send Jog Cancel through the shared writer
    Note over S,F: Do not wait for the old reply before sending cancel
    F-->>S: Fresh eligible status may be Idle
    alt The old jog result arrives
        F-->>S: Old line result, not a cancel acknowledgment
        S->>S: Drain old reply slot and check fresh non-motion status
    else Short wait expires with reply unresolved
        S->>S: Keep ordinary commands fenced
        Note over S,F: Try reset-free recovery only if independently verified
        alt Recovery confirms the response boundary
            S->>S: Check fresh non-motion status
        else Recovery unavailable or inconclusive
            S-->>C: Recovery unconfirmed
            Note over O,S: Explicit Reset remains a last resort
        end
    end
    Note over C,S: Admit ordinary work only after response and status checks
```

1. **Fence input immediately.** The jog handler rejects further requests and
   drops unsent ticks; never replay them. Keep the reservation tied to the same
   jog, session, and epoch. MachineSession checks ownership and installs a
   normal-command barrier under `gate` before waiting for its shared
   `writes` mutex. Do not acquire `normalCommands` first: ordinary
   `executeLine` holds it while awaiting the reply that cancel may prevent.
   A known-unsent first jog with no earlier owned motion needs no cancel byte
   or abandoned response slot. Do not cancel unrelated or replacement sessions.
2. **Send cancel without waiting for the reply.** Use the same writer as other
   transport writes; an already admitted write must finish or fail first.
   Invalidate queued epoch-bound work and retain a tombstone for a possibly
   transmitted line whose result is unaccounted for. Keep status polling
   available. A matching old `ok` or `error:n` drains the slot without
   completing the stopped operation or authorizing replay. Record whether the
   cancel write was sent, rejected, uncertain, or unavailable; writing the byte
   is not confirmation of physical stop.
3. **Wait briefly after cancel, then check both boundaries.** A fresh eligible
   controller observation (normally Idle) is required after the cancel and
   after the response boundary is resolved. A fresh Idle seen earlier is useful
   for the observation path and can start recovery after the brief wait, but it
   cannot resolve the response slot. A late result alone likewise does not
   establish non-motion. Neither cached Idle, silence, elapsed time, nor a
   bare `ok` can stand in for a verified response boundary. Status polling
   does not acknowledge the cancel. Alarm, disconnect, and epoch replacement
   are not successful completion.
4. **Prefer verified recovery without Reset.** If an eligible non-motion state
   is observed but the old reply does not drain in the brief wait, attempt a
   narrowly scoped, read-only resynchronization exchange only if #159 verifies
   it for the relevant firmware and transport. It must provide a recognizable,
   ordered response boundary that cannot be mistaken for a delayed reply or
   unsolicited report, move no axis, and change no coordinate offsets. Keep
   normal commands and new jog input fenced until recovery and status are
   confirmed. If that exchange is unsupported or inconclusive and the old
   reply still cannot be accounted for, report recovery unconfirmed: explicit
   Reset through the existing startup-and-status barrier remains a last resort.
   Never reset, unlock, home, or replay automatically.

This can reuse the existing pending slot, abandonment, writer serialization,
epoch/operation ownership, status observation, and explicit reset mechanisms.
The scoped jog-stop barrier can follow general Stop's admission-before-writer
pattern without reusing its confirmation semantics. A generic realtime bypass
or new command queue is not required. See the pinned
[session writer and admission](https://github.com/skasti/grbl-commander/blob/e9cff90bb2acd5d0850c37b887a0c9be681b68c4/infrastructure/src/main/kotlin/no/grblcommander/machine/session/GrblMachineSession.kt#L146-L201)
and [acknowledgment and abandonment](https://github.com/skasti/grbl-commander/blob/e9cff90bb2acd5d0850c37b887a0c9be681b68c4/infrastructure/src/main/kotlin/no/grblcommander/machine/session/GrblMachineSession.kt#L779-L824)
paths. Existing firmware Stop has its own `[MSG:Stop]` confirmation and
effects. Do not infer that marker for jog cancel or substitute general Stop
for it.

## Verification status and next tests

The pinned simulator driver (`69ca5198`, core `23bf875`, build `20261112`)
was exercised over TCP loopback with isolated settings. With a complete jog
line followed immediately by Jog Cancel in separate writes, the jog reply was
not observed in 6 of the first 30 attempts even though the controller reported
Idle and later answered an independent read-only command. All 110 repeats of
those separate writes returned the jog reply, as did 30 attempts with both in a
single write. All 60 attempts with a short delay or with the jog reply read
before cancel returned a reply. This shows a timing-dependent observation, not
a frequency estimate for FlexiHAL or proof of firmware-internal ordering.
Receipt of `ok` also does not prove that a jog entered the planner: the
[simulator's core parser](https://github.com/grblHAL/core/blob/23bf87570365a8daa33a735a98d42808a3266dbb/gcode.c#L4089-L4095)
can report success for a line whose pending jog was not admitted.

This probe did not test the application recovery handshake or run on physical
hardware. The checked-in simulator Stop case exercises general Stop, not jog
cancellation. The checked-in session tests cover queued cancellation and
response draining, not the combined jog-stop barrier.

- Controlled transport in [#159](https://github.com/skasti/grbl-commander/issues/159):
  hold the writer, cancel before/after admission, and model a permanently lost
  result and late old results on both sides of the cancel write. Assert that
  an Idle report without a drained slot never opens ordinary admission, a new
  ordinary request never consumes an old result, and that reset/session
  replacement retire the old epoch without replay. Verify that cancel does not
  wait for the ordinary-command mutex and that candidate recovery rejects late
  replies, unsolicited lookalike reports, and unanswered probes. Cover write
  rejection, uncertain write, and a temporarily blocked or slow writer.
- Simulator: confirm the post-acknowledgment case over loopback and add a
  deterministic transport fixture for the lost-reply case; do not rely on
  racing two writes over loopback to produce the early cancellation window.
- Physical verification in [#164](https://github.com/skasti/grbl-commander/issues/164):
  confirm the actual FlexiHAL build, active transport and testable stop boundary
  under the repository's [hardware verification strategy](../testing.md#verification-strategy).
  The simulator cannot establish transport-specific behavior or physical
  deceleration. The UI is not an emergency-stop system.
