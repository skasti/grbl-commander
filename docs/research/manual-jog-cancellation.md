# Manual jog cancellation evidence

Research for [#157](https://github.com/skasti/grbl-commander/issues/157) in
the [Manual Mode epic](https://github.com/skasti/grbl-commander/issues/153).
The [session guide](../grbl-session.md#jogging-and-cancellation) defines
the implemented contract. This note explains the firmware evidence and
the limits of what the host can infer.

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

A status observation and a line reply answer different questions. Both a
discarded line and an accepted line with a delayed reply can produce Idle.
An ordinary follow-up query would add another untagged reply before the
session knows who owns the first one.

```mermaid
sequenceDiagram
    participant S as MachineSession
    participant F as grblHAL
    S->>F: Jog line
    S->>F: Jog Cancel (0x85)
    S->>F: Status query
    F-->>S: Idle
    Note over S: Cancel succeeds, line reply still pending
    alt Late reply
        F-->>S: ok or error
        Note over S: Old slot clears
    else Missing reply
        Note over S: Ordinary lines remain blocked
    end
```

The diagram shows one possible ordering for an interrupted line. If the
reply arrives first, the session can account for the line while the axes
are still decelerating. Neither ordering provides a physical stop guarantee.

## Agreed MVP contract

The session uses its existing [reply correlation rules](../grbl-session.md#alarms-and-command-correlation).
It can consume a delayed reply without requiring another Idle report after
that reply. No read-only exchange has been verified to recover a lost reply.
The status query observes machine state and cannot replace a missing line
result. General Stop has separate effects and its own confirmation protocol.

The planned core handler in [#158](https://github.com/skasti/grbl-commander/issues/158)
owns the gesture and exclusive reservation. It discards unsent input on
stop and checks eligibility before requesting further motion. Sending a
cancel byte while an unrelated line is in flight risks losing that line's
input even if the latest status is Idle.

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

The [session tests](../../infrastructure/src/test/kotlin/no/grblcommander/machine/session/GrblMachineSessionJogTest.kt)
use a controlled transport to cover queued jogs and delayed or missing
replies. The [TCP simulator test](../../infrastructure/src/simulatorTest/kotlin/no/grblcommander/machine/GrblHalSimulatorTest.kt)
cancels after two acknowledged moves, observes Idle and checks the G54
offset, modal state and absence of a reset.

[Hardware verification in #164](https://github.com/skasti/grbl-commander/issues/164)
remains separate. Record the actual FlexiHAL build, driver and transport
under the [hardware verification strategy](../testing.md#verification-strategy).
The simulator cannot establish physical deceleration or the behavior of a
specific installation. The UI is not an emergency-stop system.
