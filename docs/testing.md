# Building and testing

## Prerequisites

Install JDK 21 and run the commands below from the repository root. The commands
use a local Gradle 9.8.2 installation. To use the wrapper, replace `gradle` with
`./gradlew` on Linux or `.\gradlew.bat` on Windows. The wrapper downloads Gradle
9.8.2 as needed.

## Build and test

Run the same module builds that GitHub Actions runs on Linux and Windows.

```bash
gradle :infrastructure:build :core:build :app-desktop:build
```

Gradle gives each JUnit Jupiter test method or repeated invocation a default
timeout of 60 seconds, including simulator tests. Keep shorter timeouts around
individual waits so failures identify the operation that stalled.

GitHub Actions logs each test start and result. If a test ignores interruption,
the Linux and Windows build step has a 15-minute limit. Look for tests with a
start but no result in that step's log. Linux screenshot tests can run in two
parallel workers, so check both before identifying the stalled test.

The MDI test for manual tool changes across modes logs elapsed time around
Abort, Stop confirmation and fixture cleanup to standard error. If the test
is still running after 55 seconds, a separate thread prints the test JVM's
thread stacks before the 60-second JUnit timeout. Search the desktop build
log for `[MDI tool change` to locate the last completed step and the dump.

Build and test core without configuring or compiling the Compose desktop module.

```bash
gradle :core:build --configure-on-demand
```

Core tests cover connection lifecycle, handshakes, cancellation, diagnostics,
settings validation, JSON editing and restart behavior, shared settings state and
simulated restarts. Core and desktop tests share a simulated transport through
Gradle test fixtures. Headless Compose tests cover navigation, overlay input
isolation and confirmation, plus connection form validation, serial discovery,
persistence, cancellation, timeout, reconnect and concurrent operations.

The shared [Controller](controller.md) tests use controlled transports for
exclusive workflow admission, post-connect consent and result handling,
Feed Hold during a writer wait or an operation change, continued dispatch during
a machine-reported Hold, scoped Stop confirmation and explicit reset recovery.
Coroutine virtual
time covers handshake and replacement ordering, paced polling and
bounded diagnostics under a stalled subscriber. To run this suite with the
bounded command buffer tests:

```sh
gradle :core:test --configure-on-demand --tests 'no.grblcommander.core.controller.*' --tests 'no.grblcommander.core.commands.*'
```

For visual verification, see [Compose UI screenshots](ui-screenshots.md). For
native distributions and package smoke tests, see [Versions and releases](releases.md).

## Infrastructure tests

The infrastructure suite runs on Linux and Windows. It covers GRBL framing and
parsing, TCP loopback, native serial library loading and enumeration, serial
lifecycle through an injected native adapter, and in-memory session correlation
and failure handling. The session tests also cover a Cycle Start whose
machine state changes while it waits for the writer.

```bash
gradle :infrastructure:test
```

## grblHAL simulator integration

Simulator tests run an external grblHAL simulator through the production
TCP/session stack. For the pinned Linux build, install Git, CMake and a C
compiler/build tool. The build explicitly selects GNU C17; the pinned core's
`powr` macro conflicts with the C23 math declaration exposed by newer
compiler/system-header defaults.

Build the pinned revision and its recorded submodules:

```bash
bash scripts/build-grblhal-simulator.sh
GRBLHAL_SIMULATOR="$PWD/build/grblhal-simulator/build/grblHAL_sim" \
  gradle :infrastructure:simulatorTest :core:simulatorTest :app-desktop:simulatorTest
```

Alternatively pass `-PgrblhalSimulator=/absolute/path/to/grblHAL_sim`.
On Windows, use an existing MinGW build with raw TCP support. In PowerShell:

```powershell
$env:GRBLHAL_SIMULATOR = 'C:\path\to\grblHal_sim.exe'
.\gradlew.bat :core:simulatorTest
```

The core tests exercise single-axis displacement, five rapid 1 mm steps,
incremental wheel pulses, continuous jogging with
explicit cancellation and automatic cancellation on pulse inactivity through
`Controller.jogging`. The cancellation scenarios request 30 mm/min, matching
the infrastructure TCP cancellation test. At 600 mm/min the pinned Linux
simulator can report Jog beyond the one-second confirmation window.
Local builds can differ from the pinned Linux build in timing and enabled
features. The [hard-limit recovery test](grbl-alarms.md#verification-coverage)
runs only on Linux. It toggles the simulated X limit through piped stdin.
The [Windows simulator](https://github.com/grblHAL/Simulator/blob/bfbb08fea98f0131db5a5e33287330638d3d6c92/src/platform_windows.c#L126-L132)
reads console keystrokes instead.

The opt-in `simulatorTest` tasks run separately from `test`/`check` and require
the simulator binary. Each test process gets an isolated working directory/EEPROM,
uses `-p <port>` for raw TCP and waits for readiness with a deadline. Bounded
graceful or forced cleanup runs in `finally`, including on assertion failures.
Tests cover `$I`, parsed `?` status, `$G`, command rejection, peer disconnection,
process cleanup, manual tool change continuation and Abort with a buffered line,
acknowledgment after a six-second dwell, Stop during a dwell followed by ordinary dispatch,
[alarm recovery](grbl-alarms.md#verification-coverage) and
[controller storage](filesystem.md#grblhal-controller-storage) on a PosixFs
mount over TCP, including text loading, CRLF normalization and the next
command after lease release. The core macro test mounts two nested files with
`-d`, resumes the outer `M0` with Cycle Start and verifies the following
units change with `$G`. The in-memory replay injects the extra `ok` replies
associated with legacy macros because the pinned simulator suppresses
successful internal replies while a file stream remains active.

The desktop task runs headless Compose tests tagged `simulator` with isolated
JSON configuration files. Program mode opens a temporary file through File Explorer,
starts it with F1 and waits for the simulator to request a manual tool change.
The test checks the tool number, resumes via the dialog’s F1 softkey and
verifies completion of the same operation. It checks Idle and reads `$G` over
TCP to confirm that the units changed from G21 to G20 after M6. Terminal
tests submit T1 M6, wait for the command to retire and exercise F1 Cycle Start
and F7 Abort separately. Both paths must restore Terminal and reach Idle.

Linux CI runs the infrastructure, core and desktop simulator tasks and
uploads their HTML reports and XML results in `grblhal-simulator-test-reports`.
Physical serial ports,
virtual-PTY simulator integration and controller hardware are outside the
automated coverage.
The upstream simulator is experimental with approximately real-time timing;
passing these tests is not evidence of physical-machine safety.

## Settings isolation

Use a per-test JUnit `@TempDir` for configuration file tests. Desktop unit tests
supply in-memory storage and explicit native root loaders. Never use the
operator’s configuration directory or JVM Preferences in tests.

## Verification strategy

Test successful behavior and relevant failure modes. Machine-independent
behavior must be testable without CNC hardware. Prefer
recorded reports for framing and parsing, in-memory transports and the upstream
simulator for state transitions and failure handling, and deterministic
machine-state fixtures for the UI. Linux and Windows CI cover shared behavior
and relevant platform integrations. Native packaging is checked on the target OS.

As the planned workflows gain implementations, cover streaming flow control,
execution interruption and failure, conflicting operation requests and
cancellation. Use representative G-code and grblHAL macro repositories for
analysis, invocation, parsing and Program Setup regressions. Simulated scenarios
should include delays, missing responses, errors, alarms, disconnects and tool
change pauses as applicable.

Linux is the primary environment for physical CNC integration. Verify relevant
shared behavior on both supported operating systems before claiming general
support. Automated tests and simulated controller responses cannot establish
physical-machine safety. Claim physical-machine verification only for behavior actually exercised on
hardware, and identify the controller and behavior tested. Apply this care
to motion, probing, tool changes, offsets and program execution.
