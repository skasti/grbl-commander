# GRBL Commander architecture

GRBL Commander is a Kotlin/JVM desktop operator interface for GRBL-compatible
CNC machines, with grblHAL as the primary target. The Compose shell is designed
for touchscreen use and supports mouse and keyboard input. The application
presents controller observations, takes operator input and coordinates
communication. The controller owns motion planning, real-time execution,
machine I/O and controller-side macros.

## Modules and dependencies

Three Gradle modules run in one desktop process. Compile-time dependencies
follow the arrows below.

```mermaid
flowchart TD
    desktop[":app-desktop · Compose presentation and wiring"]
    core[":core · application workflows and contracts"]
    infrastructure[":infrastructure · GRBL, I/O and persistence"]
    desktop --> core --> infrastructure
```

| Module | Owns |
| --- | --- |
| `:app-desktop` | `Main` wires startup and shutdown. `CommanderApp` shares one [Compose-aware controller](screen-stack.md#screen-owned-softkey-contract) across mode roots and shared UI. Screens own interaction, view state and drafts. |
| `:core` | `core.connection` owns endpoint and draft models, persisted settings, validation and session construction. `core.commands` owns source-tagged commands, results and the bounded operation buffer. `core.controller` owns the application Controller, session lifetime, polling, traffic history and exclusive operation reservation. Each operation owns its execution policy. |
| `:infrastructure` | `machine.session` owns session synchronization, `machine.protocol` owns GRBL framing, `machine.firmware` owns the build information model and tag parsing, and `machine.settings` owns setting observations and value parsing. `machine.transport` owns shared byte transport and exclusive transport views. Its `tcp` and `serial` subpackages own their I/O, and `serial` also owns discovery and configuration. `configuration` selects per-user paths and stores opaque text records. |

Core re-exports the infrastructure API used in its public contracts.
Presentation can read shared values such as `MachineSnapshot` and traffic
events. Screens access workflows through core. Core selects and constructs
the session and transport at its connection boundary. Infrastructure depends
on neither core models nor Compose.

## Desktop configuration

Core owns versioned, formatted UTF-8 JSON for [connection.json](controller-connection.md#settings-startup-and-shutdown)
and [native-roots.json](filesystem.md). Infrastructure stores each independently
in the per-user directory below. `ConfigurationDirectory` lists direct regular
files in a named subdirectory in filename order and supplies a `ConfigurationFile`
for each record. Listing a missing directory returns an empty list and creates
nothing. Other I/O errors propagate.

- Windows uses `%LOCALAPPDATA%\GRBL Commander` (fallback `AppData\Local\GRBL Commander` under the user home).
- Linux uses `$XDG_CONFIG_HOME/grbl-commander` for an absolute XDG path and
  `~/.config/grbl-commander` otherwise.

Desktop owns the [TextMate definitions](gcode-editor.md#syntax-definitions)
in the `syntax/` subdirectory.

At startup the application creates each missing settings file independently.
Existing files, including malformed ones, are left untouched during startup.
Edit the files while the application is closed and restart to apply changes.
Saving creates the directory as needed and replaces the selected file from a
temporary sibling, atomically where supported. Existing JVM Preferences are
ignored and left untouched. Users upgrading from Preferences must reconfigure
their connection and native roots once.

## Desktop package ownership

Package names are relative to `no.grblcommander.desktop`. Edges show the
package hierarchy.

```mermaid
flowchart TD
    desktop["desktop · Main"]
    desktop --> mode["mode"]
    desktop --> ui["ui · CommanderApp and shared state utilities"]
    mode --> operator["mode.program · mode.manual · mode.mdi"]
    mode --> shared["mode.shared · ProgramEditor"]
    mode --> utils["mode.utils"]
    utils --> connection["mode.utils.connection"]
    utils --> terminal["mode.utils.terminal"]
    ui --> layout["ui.layout"]
    ui --> navigation["ui.navigation"]
    ui --> components["ui.components"]
    components --> controls["controls"]
    components --> dialogs["dialogs"]
```

| When adding | Where it belongs |
| --- | --- |
| An operator mode, screen, or feature-specific dialog | Keep the screen, local state, helpers and fixtures in its owning `mode.*` package. Util's connection and Terminal flows have separate owners. Use a shared mode package only if concrete flows are genuinely shared. Wire mode roots in `CommanderApp`. |
| A generic UI component | Keep general controls and dialogs independent of application domain logic. Supply state, data and callbacks from the caller. Use `ui.components.controls` for controls and `ui.components.dialogs` for dialogs. |
| A domain-specific control | A shared control in `ui.components.controls` may depend directly on a relevant service in `core` when that dependency is intrinsic to its purpose. For example, `DigitalReadout` observes the shared `Controller`. |
| A stack, softkey or layout contract | Keep routing, screen lifecycles, typed results and softkey binding in `ui.navigation`. Keep shell regions, tiles and workspace sizing in `ui.layout`. |
| A state owner | Keep feature interaction state in the screen and reusable input state in its control. Move shared application state, workflows, validation and persistence policy into core. Obtain live machine facts from the session through the shared connection. |
| A protocol, storage or platform adapter | Put GRBL semantics, technical state, device I/O and storage adapters in infrastructure. Isolate native desktop concerns such as windowing and packaging at their integration boundary. Keep core portable and independent of Compose, native APIs and transport-specific libraries. |
| A package or Gradle module | Extend the existing owner when responsibilities are cohesive. Create a package for a distinct, implemented responsibility. Add a Gradle module only for a concrete benefit such as dependency isolation, separate reuse or independent testing. |

Keep direct session access, transport concerns, discovery and mode-specific
decisions outside shared controls. Shared UI stays independent of `mode.*`.

Name screens by their operator-facing role, for example `Editor`,
`FileExplorer`, `ManualMode` or `Terminal`. Use a `Screen` suffix only to
distinguish a same-named model or service. Give each primary top-level type a
same-named file. A small supporting result or helper may share its owner's file
when it forms part of the same contract and has no independent use.

## Design constraints

- **One communication path.** Coordinate all writes through the shared session.
  Realtime commands must stay responsive independently of ordinary line
  acknowledgments during normal GRBL communication. The session arbitrates
  [exclusive transport leases](grbl-session.md#exclusive-transport-leases)
  for infrastructure exchanges. Keep UI code independent of machine transports.
- **The controller is authoritative.** Check confirmed state before an
  operation. Treat loss of communication as unknown machine state and show
  stale values explicitly. Determine physical completion from controller
  observations. See [what an acknowledgment represents](grbl-session.md#handshake-and-command-acknowledgment).
- **Machine safety.** Prevent conflicting motion or program operations.
  Require explicit confirmation where appropriate. Distinguish warnings,
  alarms, holds and emergency-stop conditions. Reconnect must never replay
  uncertain commands or resume interrupted motion. Resumption of interrupted
  operations always requires explicit action. Physical emergency-stop circuits
  and machine-level interlocks operate independently. Use established grblHAL
  protocol semantics.
- **Separate analysis, visualization and execution.** Report unresolved G-code
  and uncertain progress. A preview cannot prove safe execution. Preserve
  program and macro source and use controller-defined macro interfaces. See
  [controller compatibility requirements](grbl-session.md#controller-compatibility-requirements)
  for optional capabilities.
- **Linux and Windows share the JVM codebase.** Prioritize Linux touchscreen,
  serial/USB and kiosk operation, including scaling, X11/Wayland and device
  permissions. Isolate platform integrations and document intentional platform
  differences, including Windows alternatives or limitations. Keep Linux-only
  dependencies out of shared code. Optional native integrations should degrade
  gracefully. JVM modules are shared across platforms. Introduce platform-specific source sets
  only when concrete behavior requires them. macOS is outside the supported
  release matrix.
- **Verification.** Follow the [testing strategy](testing.md#verification-strategy)
  for machine-independent tests, cross-platform coverage and hardware checks.

## System guides

| Guide | Scope |
| --- | --- |
| [Desktop UI layout](ui-layout.md) | Persistent shell, operator modes and supported interaction model |
| [Screen navigation and softkeys](screen-stack.md) · [Dialogs](dialogs.md) | Retained stacks, input isolation, typed results, softkey placement, binding and paging, and dialog primitives |
| [Workspace grid sizing](layout-grid-unit.md) · [Touch keypads](keypads.md) · [G-code editor](gcode-editor.md) | Grid sizing, keymaps and reusable editing |
| [Controller](controller.md) | Shared Controller lifecycle, workflow admission and bounded dispatch |
| [Controller connection and settings](controller-connection.md) | Core lifecycle, startup, persistence, polling, admission, traffic aggregation and the Util form |
| [GRBL session](grbl-session.md) · [grblHAL alarms](grbl-alarms.md) | Transports, protocol, correlation, recovery, session events and firmware alarm details |
| [Machine settings](machine-settings.md) | Observing controller settings, interpreting reports and refreshing values |
| [Program filesystem](filesystem.md) | Shared filesystem contract, native roots and controller storage |
| [Terminal and traffic diagnostics](terminal.md) | Operator console, traffic presentation and command recall |
| [Machine operations](machine-operations.md) · [Programs, macros and tools](programs-macros-tools.md) | Operation lifecycle and progress, Program browsing, DRO presentation, core jogging, analysis, controller macros and tools |
| [Building and testing](testing.md) · [UI screenshots](ui-screenshots.md) · [Release process](releases.md) | Verification commands and coverage, visual review and native packaging |
