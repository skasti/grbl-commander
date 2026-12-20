# Agent Instructions

These instructions apply to architectural discussions, feature planning, issue
creation and refinement, implementation, and code reviews in GRBL Commander.

## 1. Read the documentation first

Start by reading:

- `README.md`
- [Architecture overview](docs/architecture.md) for module and package ownership.
- The [system guides](docs/architecture.md#system-guides) for the contracts affected
  by the task. For desktop changes, start with the [UI layout](docs/ui-layout.md).

## 2. Keep documentation and implementation consistent

**Documentation and implementation must remain consistent.**

Whenever a change affects documented behavior, architecture, responsibilities,
interfaces, or limitations, update the relevant documentation in the same pull
request. When an architectural decision changes, check whether affected issues
also need updates.

This includes:

- Introducing or changing application components.
- Changing boundaries or responsibilities between components.
- Adding or modifying public interfaces and contracts.
- Changing machine communication or command execution behavior.
- Adding or changing supported controller capabilities.
- Introducing new application modes or workflows.
- Changing macro, program, or tool-management behavior.
- Changing platform compatibility or requirements.

Document each contract in the guide belonging to its owner. Other documents
should reference that guide instead of duplicating the contract. Brief
contextual summaries are acceptable, but avoid multiple authoritative
descriptions of the same behavior.

Use Mermaid to explain flows, sequences, package structure, dependencies and
nesting when the relationships are easier to follow visually. Keep each
diagram focused and place detailed contracts alongside it.

Use [main-branch screenshot assets](docs/ui-screenshots.md#screenshots-in-documentation)
for screenshots in committed documentation.

### When documentation and implementation disagree

Determine whether:

1. The implementation is incorrect and should be brought into alignment with the
   documented architecture.
2. The documented architecture needs to change because a different design is
   justified.
3. The documentation is outdated or inaccurate and needs correction.

Resolve the discrepancy explicitly.

Do not change documentation merely to justify an implementation shortcut or
accidental architectural deviation.

Significant deviations from documented architectural decisions must be explained
in the pull request.

## 3. Documentation describes the current architecture

Documentation describing implemented functionality must explain GRBL Commander
**as it currently exists**, as though the architecture had been designed that
way from the beginning.

- Describe current contracts, behavior, responsibilities, and limitations
  directly.
- Do not narrate implementation history, refactorings, or migrations.
- Avoid historical language such as "previously", "now", "new", "original
  implementation", or "after this change".
- Update existing documentation coherently instead of appending descriptions of
  changes.
- Keep historical context and migration notes in pull requests, changelogs, or
  dedicated migration documents.

### Distinguish architecture, implemented features, and plans

The architecture overview defines cross-cutting boundaries. System guides may
also describe requirements for future functionality.

Clearly distinguish between:

- **Architectural requirements and design decisions** — Contracts that
  implementations must follow.
- **Implemented functionality** — Behavior that actually exists and has been
  verified.
- **Planned functionality** — Intended behavior that is not yet available.

Do not present planned functionality as implemented.

Do not remove valid architectural requirements merely because the corresponding
functionality has not yet been implemented.

Documentation must remain useful both as an architectural reference and as an
accurate description of actual functionality.

## 4. Evaluate requirements and respect architectural boundaries

- Identify the concrete problem and what happens if it remains unsolved.
  Distinguish technically possible outcomes from undesirable, unacceptable,
  and dangerous ones. Leave acceptable edge cases and races alone.
- Check existing behavior and guarantees in the firmware, protocol, libraries,
  and lower layers before adding application logic.
- Assign each responsibility to its natural owner based on the documented
  architecture and intended behavior. Component names alone do not establish
  ownership. Reuse or extend the existing owner and avoid duplicating its logic
  across layers.
- Choose the simplest design that satisfies the actual requirements and
  preserves safety and correctness. Require a concrete justification for added
  restrictions, callbacks, abstractions, state, or recovery mechanisms.
- Challenge requirements whose cost is disproportionate to the problem. Discuss
  the trade-offs before implementing them. Follow agreed architectural decisions
  and document and test any justified changes.
- Identify verified facts, assumptions, recommendations, and agreed decisions
  explicitly in discussions, issues, and reviews.

## 5. Cross-platform requirements

Apply the [platform requirements](docs/architecture.md#design-constraints)
and verify behavior using the [testing guide](docs/testing.md#verification-strategy).

## 6. Machine control and safety

Apply the [machine safety constraints](docs/architecture.md#design-constraints)
and the relevant [session protocol contracts](docs/grbl-session.md). Changes
affecting motion, probing, tool changes, offsets or program execution require
the [hardware verification guidance](docs/testing.md#verification-strategy).

### Firmware and integration references

For work involving machine communication, command execution, or machine state,
consult the relevant source and documentation before defining requirements or
drawing conclusions about firmware behavior.

- [grblHAL Core](https://github.com/grblHAL/core) is authoritative for standard
  firmware behavior, protocol semantics, and guarantees.
- [skasti/grblHal-core (flexihal_nov)](https://github.com/skasti/grblHal-core/tree/flexihal_nov)
  is believed to be installed on the project owner's CNC machine. Use it as a
  compatibility reference and as the authority for its custom extensions,
  including string registers.
- [ioSender](https://github.com/terjeio/ioSender) shows established integration
  approaches and practical problems. Validate its assumptions and policies
  against firmware behavior and GRBL Commander's needs. Choose a simpler or
  different approach when those allow it.

Identify what firmware guarantees, what a reference implementation assumes or
chooses, what GRBL Commander's infrastructure already guarantees, and what the
application must implement. Check firmware revisions, drivers, plugins, and
configuration. Verify availability before relying on upstream features in older
or customized builds or on custom extensions in standard grblHAL. Cite the
relevant source and revisions when a decision depends on firmware behavior.

## 7. Testing and verification

Follow the [verification strategy](docs/testing.md#verification-strategy).
Test required behavior and invariants through the relevant contracts. Avoid
assertions about implementation details or guarantees beyond the agreed
requirements. Report incomplete testing and unverified behavior explicitly.

### Screenshot coverage for UI changes

For visible UI changes, follow the [Compose screenshot coverage requirements](docs/ui-screenshots.md#screenshot-coverage-for-ui-changes).
Mark UI content whose displayed value may vary between otherwise equivalent
executions with `Modifier.volatileContent()`. Apply the marker to the smallest
meaningful element. Ordinary state-dependent content does not qualify solely
because it can change. When a screenshot deliberately exercises predictable
values in marked content, use `maskVolatileContent = false` for that checkpoint.
See [volatile content](docs/ui-screenshots.md#volatile-content) for inline text
and comparison behavior.

## 8. Keep implementations focused

- Do not create separate modules merely for organizational symmetry.
- Reuse established domain models and components.
- Avoid duplicating logic across UI modes.
- Keep domain logic independent of presentation frameworks.
- Avoid unrelated refactoring while implementing a task.

If a task reveals architectural shortcomings, address them deliberately rather
than introducing workarounds that undermine established boundaries.

### Package organization

- When adding or moving code, check whether the package contains distinct
  features or implementations. Types that share a feature prefix, have their
  own helpers and tests, or depend on a specific platform API can indicate a
  distinct responsibility.
- Use a subpackage for a responsibility within its parent. Move types to a
  sibling package when they belong to a distinct responsibility at the same
  level. Use an existing package when it already owns that responsibility.
- Name each package for what it owns and keep its types, supporting code and
  tests together. Keep shared contracts and utilities in the common parent
  when they belong to the parent's responsibility. Keep a package together
  when its types serve one cohesive responsibility.

Suppose `app.reports` contains the `ReportGenerator` interface and its only
implementation, `SpreadSheetGenerator`. When adding `PdfGenerator`, keep
`ReportGenerator` in `app.reports`, move `SpreadSheetGenerator` to
`app.reports.spreadsheet`, and put `PdfGenerator` in `app.reports.pdf`.
`app.notifications` could be a sibling of `app.reports` and own notification
delivery for reports and other features.

### UI packages, screen names, and source files

Follow the [desktop package ownership rules](docs/architecture.md#desktop-package-ownership)
for screen placement, shared UI dependencies, names and source files.

### Deprecated APIs

- Do not introduce deprecated APIs when a supported replacement is available.
  Check the deprecation guidance and use the replacement that matches the
  project's dependency versions.
- Do not suppress a deprecation warning just to retain an old API. If a
  replacement cannot meet the requirement, keep the suppression as narrow as
  possible and add a comment explaining why it is necessary.
- For bundled UI images, use [the Compose resource API](docs/ui-layout.md#persistent-shell).

### Timing values

- Prefer `kotlin.time.Duration` for timeouts, delays, polling intervals, retry
  intervals and other time spans whenever an API provides a `Duration`-based
  parameter or overload. Use it instead of primitive `Int` or `Long` values
  representing milliseconds or another time unit.
- Express units where a duration is defined, such as `5.milliseconds` or
  `2.seconds`. Use unit-neutral names for `Duration` values, such as
  `connectTimeout`, and convert to numeric units only at boundaries where an
  external API requires them.
- Avoid unexplained timing literals. Define meaningful, repeated or adjustable
  durations as named constants at the owning component level; use package-level
  constants when multiple components share the same timing policy. Keep
  one-off values inline when extracting them would add no clarity.

## 9. Commits

- Give each commit one purpose with a small to medium scope. Split changes
  that can be reviewed and understood independently. Keep the implementation,
  tests and documentation for the same purpose together.
- Use the first line of the commit message to state the main purpose as a
  concise, imperative sentence. Add a body when the reason for the change or
  other context would help a reviewer.
- Before each commit, optimize imports in every changed Kotlin file included in
  the commit. Use the IDE's Optimize Imports action or an equivalent import-only
  tool to remove unused imports and order the remaining imports.
- Prefixes such as `fix:`, `feat:` and `chore:` are optional.

For example, `Migrate serial-communication-related components to transport.serial`
is one commit. Moving TCP components to `transport.tcp` is a separate commit.

## 10. Issues, pull requests, and reviews

Describe the purpose and concrete problem, desired behavior, component
ownership, necessary constraints, and verifiable acceptance criteria in issues.
Specify implementation details only when they capture deliberate architectural
decisions.

In reviews, check the implementation against the issue and documented contracts.
Evaluate whether the requirements are justified and whether they or the
implementation add unnecessary complexity.

### Choose the owning layer before splitting work

Apply the [module ownership rules](docs/architecture.md) when deciding where a
change belongs:

- **Infrastructure** owns device and protocol mechanics, I/O, persistence,
  and the technical guarantees it must enforce, such as command ordering and
  reply correlation. Keep workflow decisions out unless they must live there
  to uphold one of those guarantees.
- **Core** owns application rules and workflows: what is allowed, when work
  starts or stops, and how application actions coordinate infrastructure.
  Keep these rules independent of Compose and shared across inputs.
- **Desktop app** owns presentation, view state, input handling and wiring.
  Translate mouse, touch and keyboard input into core requests; do not
  duplicate workflow or protocol policy in the UI.

For example, MachineSession sends an individual jog request, handles cancel
and maintains reply correlation. The core JogHandler decides when ongoing
input should request more movement and whether to admit it. The desktop wheel
recognizes the gesture, reports input and displays feedback.

### One implementation layer per issue and pull request

Scope each implementation issue and PR to one production layer:
`:infrastructure`, `:core`, or `:app-desktop`. Name the owning layer in the
issue and PR. When a feature needs more than one layer, track it in an epic or
umbrella issue and split the implementation into linked, independently
reviewable issues and PRs. State the dependency order and land the lower-layer
contract before its caller. For example: session protocol first, Controller
workflow second, desktop wiring last.

Keep relevant documentation and tests with the change. Cross-layer integration
tests are welcome and do not count as cross-layer implementation, but do not
change another layer's production code just to make a test or PR pass. If a
change genuinely cannot be split into buildable steps, agree the exception with
the maintainer before implementation and explain why in the issue and PR.

### Completion and PR description

Before considering a task complete:

1. Verify that the implementation follows relevant documentation.
2. Update documentation affected by the change.
3. Ensure documentation accurately distinguishes implemented behavior from
   planned functionality.
4. Add or update relevant tests.
5. Run available checks appropriate to the change.
6. Review the change for violations of architectural boundaries.
7. Identify unresolved limitations and unverified behavior.

Pull requests should explain:

- What functionality changed.
- Any significant architectural decisions or deviations.
- Which documentation was updated.
- What testing was performed.
- Any remaining limitations or risks.

**A change that makes the implementation and documentation inconsistent is not
complete.**
