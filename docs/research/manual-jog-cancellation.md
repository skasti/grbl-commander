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

## Verification status

The observations above are source-derived. The physical FlexiHAL driver/plugin
revision, active interface, and timing remain unverified. No command was sent
to a physical machine.
