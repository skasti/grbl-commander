# Controller connection and settings

## Application connection ownership

Desktop creates one [Controller](controller.md) above the retained mode stacks.
Program, MDI, Terminal, the header and connection settings observe the same session.
`CommanderApp` provides this instance through `LocalController`.

`ControllerEndpoint.Tcp(host, port)` and `ControllerEndpoint.Serial(configuration)`
select `machine.transport.tcp.TcpTransport` and
`machine.transport.serial.SerialTransport` through a small factory. Serial uses
`machine.transport.serial.SerialConfiguration` unchanged, including its
115200/8N1/no-flow-control defaults (DTR on, RTS off). Native serial-port lookup
occurs at connect rather than endpoint selection. `ControllerEndpointDraft`
validates editable fields without DNS lookup or I/O. TCP uses an explicitly
entered port (1–65535). Serial permits manual Windows port names and Linux
device paths, including devices absent from discovery.

## Settings, startup and shutdown

`ControllerSettings` in core owns the observable saved `configuration`, separate
from the active session endpoint and a screen's unsaved draft. Its load/save
workflows serialize configuration access, validate loaded/edited values and
publish configuration after a successful read/write. Desktop starts one lazy startup job after presentation is ready. It loads
the saved endpoint and requests a startup connection if the record is valid.
Explicit settings actions supersede delayed startup. Save prevents startup
admission through Controller and lets an admitted handshake continue. A settings file read error
is visible in connection settings and leaves machine health disconnected.
Connection failures are available through Controller health. Startup never
requests a reset, retries, navigates or resumes motion. On window exit, Main
cancels and joins startup, awaits Controller.close() and joins its application job.

Core stores the complete form once in `connection.json` in the
[per-user directory](architecture.md#desktop-configuration). For example,

```json
{
  "version": 1,
  "transport": "TCP",
  "tcp": { "host": "cnc.local", "port": "1234" },
  "serial": {
    "port": "COM3", "baudRate": "115200", "dataBits": "8",
    "stopBits": "ONE", "parity": "NONE", "flowControl": "NONE",
    "dtr": true, "rts": false
  },
  "postConnect": {
    "resetController": false, "firmwareInfo": "BASIC",
    "parameters": true, "parserState": true
  }
}
```

The first load creates a missing file with the default form. The serial port
is empty, so startup stays disconnected. Fill in `serial.port` or set
`transport` to `TCP` and fill in `tcp.host` and `tcp.port`.

All fields are required. Text inputs retain their exact strings, including
empty inactive fields. The draft builds and validates the selected endpoint
(`TCP` or `SERIAL`). Missing, malformed, incomplete or unsupported records
leave the endpoint unselected and restore the default form. Core dispatches
storage I/O and propagates read and write failures. Only successful saves
publish the updated configuration.

`machine.transport.serial.SerialPortDiscovery` in `:infrastructure` enumerates
jSerialComm ports on the I/O dispatcher, returning device paths/names and
descriptive labels without opening ports or changing control lines. Empty
discovery and native/permission failures are distinct results. Cancellation
propagates. Discovery is advisory, so manual device entry remains valid
independently of its result. Presentation requests discovery through
`ControllerSettings.discoverSerialPorts()`. The native adapter and enumeration
remain in infrastructure.

## Explicit connection actions

Desktop connection settings orchestrate explicit load/save/connect/disconnect
requests through the existing owner. Replacing or disconnecting a connected or
connecting session requires explicit interruption confirmation. Save only
persists configuration. It neither opens nor reconfigures a session. Connect saves only after successful handshake.
A subsequent storage failure leaves connected health visible. Cancellation during
handshake closes the unfinished attempt. Disconnect remains available during it.
The settings screen tracks its one active job as Save, Connect or Disconnect.
The application reports handshake completion before persistence begins, so this
phase does not depend on later connection-health changes. Disconnect can replace
only Connect, awaiting cancellation/cleanup of an unfinished
handshake, or awaiting its settings save if handshake has completed. If the
session has already failed and been disposed, the form shows the failure
detail and failed health. Save and a
running Disconnect cannot be cancelled by another Disconnect action. Workspace
buttons and softkeys share the same enabled predicate, and callbacks also guard
against repeated activation.

## Post-connect policy and connection drafts

Both endpoint types use `PostConnectActions`. Reset defaults off. Firmware info
defaults to $I, and $# and $G queries default on. Desktop requires consent for
each manually requested reset. The Controller reserves its
[post-connect workflow](machine-operations.md#manual-commands-and-post-connect-work)
at handshake. A manual Connect persists the complete draft independently of that
workflow. The connection screen distinguishes waiting for the initial
status from running post-connect actions. Saving settings can finish while
the Controller still reports `CONNECTING`. See [Controller readiness](controller.md#session-and-execution-ownership).
Terminal traffic shows the firmware responses. Firmware queries also
populate the [session's structured firmware information](grbl-session.md#firmware-information).
The default `$I` can provide an extended report depending on the controller build.

## Util navigation

The [desktop header](ui-layout.md#operator-interaction-and-modes) selects
Util. Connection screens stay on its stack.

`CommanderApp` retains one Util stack rooted at `mode.utils.terminal.Terminal`
per window. Terminal is visible on first entry to Util. Its R8 **🔗 Connection** opens
`mode.utils.connection.ControllerConnectionSettings` above it with an explicit
parent. The form replaces this key with R8 **⌨ Terminal**, which
returns to the same root state. These are navigation actions labelled for their
destination, not selected-screen or connection-health indicators. Terminal has no
self-selection key. Switching modes restores an open settings screen. Settings
replaces both banks and never inherits Terminal filters or realtime actions.

## Connection form

![Serial connection settings with device, baud rate and bottom softkey actions](https://raw.githubusercontent.com/skasti/grbl-commander/pr-assets/main/connection-serial-defaults/1024x720.png)

Connection settings retain a complete serial/TCP draft separate from the active
endpoint. Selecting a field enables native text editing, selection and paste in
place, with a touch keypad to its right. The field uses the appropriate [touch keypad](keypads.md#connection-field-keymaps).
F7 or keypad Enter applies the field to the draft. F8 cancels the edit. The
form remains visible with the field-edit softkeys until the edit closes.
The form and keypad scroll as needed on constrained viewports.

| Slot | Serial | TCP |
| --- | --- | --- |
| F1 | Toggle to TCP | Toggle to Serial |
| F2 | Select Port 🔗 | Edit Hostname/IP |
| F3 | Select Baud 📈 | Edit Port |
| F4 | Advanced 🎛️ | Unassigned |
| F5 | Post-Connect Actions | Post-Connect Actions |
| F6 | Connect / Disconnect | Connect / Disconnect |
| F7 | Save | Save |
| F8 | Restore saved/default form | Restore saved/default form |

Switching transport retains unsaved field values. The form owns its draft,
validation and error display. F6 reflects the shared lifecycle and can cancel
a pending handshake. The form shows progress, actual endpoint, failures and
stale or unavailable observations. It uses
a [typed interruption confirmation](dialogs.md#basedialog-and-modaldialog).
The form assigns F1 **Disconnect** or **Disconnect and connect** and F8
**Cancel**. F2 and F3 are blank while it is open. Cancellation preserves the
parent form and draft. The parent applies a confirmed result through core.
Closing the form cancels unfinished form work. An established session outlives the screen.

F8 confirms replacing dirty edits with the latest saved complete form, including
the selected transport, both transport fields and post-connect choices. Without
a valid saved record it restores blank endpoint fields and normal defaults.
This restore action has no controller I/O, including reset.

Port and baud choices use the shared [option selector](dialogs.md#optionselectdialog).
Inline editors replace both key banks.

Port selection starts discovery each time it opens. While discovery is pending,
the dialog shows a loading message and allows cancellation. Empty or failed
discovery points to manual entry. Devices are advisory and may disappear before
connection. The baud selector offers common rates including 115200, and the
baud field also permits custom entry.

Advanced serial settings own a separate draft. F1 cycles data bits 5–8, F2 stop
bits, F3 parity, F4 flow control, F5 DTR and F6 RTS. F7 Save applies to the parent
draft with green positive emphasis. It does not persist. F8 cancels unchanged
values immediately or asks before discarding changed values. Initial values use
the [serial defaults](#application-connection-ownership).

The shared Post-Connect Actions screen uses F1 reset Off/On, F2 firmware info
Off → $I → $I+ → Off, F3 parameters $#, F4 parser state $G, F7 Save & return
and F8 Cancel. Initial values follow the [post-connect defaults](#post-connect-policy-and-connection-drafts).
Saving returns choices to the parent draft. Cancellation discards local edits.
The screen shows the reset consequences. Manual connection with reset selected
requires a separate Ctrl+X confirmation.
