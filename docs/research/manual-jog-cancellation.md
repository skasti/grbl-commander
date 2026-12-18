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

## Verification status

The observations above are source-derived. Exact driver behavior, representative
ordering cases, and recovery recommendations require the remaining investigation.
No command was sent to a physical machine.
