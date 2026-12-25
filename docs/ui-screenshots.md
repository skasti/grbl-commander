# Compose UI screenshots

## Local capture

Capture the welcome screen, Program, Terminal, MDI, DRO and connection settings locally with
[JDK 21 and Gradle 9.8.2](testing.md#prerequisites):

```bash
gradle :app-desktop:test -PuiScreenshots \
  --tests 'no.grblcommander.desktop.mode.program.WelcomeTest' \
  --tests 'no.grblcommander.desktop.mode.program.EditorTest' \
  --tests 'no.grblcommander.desktop.ui.components.dialogs.FileExplorerTest' \
  --tests 'no.grblcommander.desktop.mode.shared.ProgramEditorTest' \
  --tests 'no.grblcommander.desktop.mode.mdi.MdiModeTest' \
  --tests 'no.grblcommander.desktop.ui.components.controls.DigitalReadoutTest' \
  --tests 'no.grblcommander.desktop.mode.utils.terminal.TerminalTest' \
  --tests 'no.grblcommander.desktop.mode.utils.connection.*' \
  --tests 'no.grblcommander.desktop.ui.UiScreenshotsTest'
```

The opt-in test task uses up to two parallel test JVMs and writes PNGs to
`app-desktop/build/ui-screenshots/<scenario>/<width>x<height>.png`.
It uses the production Compose shell, welcome screen, Terminal/MDI screens, connection forms and
editors, and deterministic in-memory controller/discovery fixtures. The headless Skiko test surface uses software
rendering at 1× density. It captures the application client area, so native
window decorations, platform font rendering and scaled displays can differ.
The tests check keyboard paging, command submission and input focus separately
from capture. PNGs are for visual inspection. Capture ownership is recorded alongside
the images so PR review selection can include modified capture tests without
hardcoding scenarios in CI. The connection capture tests in `mode.utils.connection`
own their checkpoints by flow.

The following table lists the implemented capture set. See
[screenshot coverage requirements](#screenshot-coverage-for-ui-changes)
when changing visible UI.

| Directory | Captured state |
| --- | --- |
| `manual-tool-change`, `manual-tool-change-generic` | Window-level prompt with and without an identified tool |
| `welcome` | Program welcome screen at startup |
| `manual-disconnected`, `manual-connected`, `manual-mpg-active` | Manual workspace with the wheel unavailable, ready, and held with ordinary UI controls locked, including a confirmed G59.1 selection |
| `manual-extra-axis` | Manual with A beside Z and a four-axis selector |
| `manual-increment` | Manual step adjustment between shortcuts, with the value field aligned to the − and + buttons |
| `manual-jog-rejected`, `manual-jog-cancel-unconfirmed` | A rejected jog during wheel capture and stacked failure notifications below the logo, clear of the direction buttons and Stop |
| `virtual-mpg-replay-collage` | Single-size MPG diagnostic showing the eight replay paths and measured tick events |
| `program-explorer`, `program-explorer-native`, `program-explorer-loading`, `program-explorer-unavailable` | Expanded multi-source explorer with a file selected, native file metadata, pending listing, and folder access failure |
| `program-editor`, `program-editor-read-error` | A wrapped comment in a read-only file, then a failed read retaining the selected row |
| `program-editor-view`, `program-editor-edit` | Writable program with comments, O-word control flow, a selected compact move and Edit, Follow, Format, Executing and Sent off, then all on with modified source and second keypad pages |
| `program-line-cleared`, `program-line-deleted` | Enter preserves a blank first row and selects the next row. Backspace removes the blank row and selects the remaining row. |
| `program-insert`, `program-destination`, `program-filename` | Untitled insertion, destination folder and filename for first save |
| `program-presentation` | Presentation Options with all four display toggles off |
| `program-editor-running` | Program streaming a modified buffer with editing, replacement and F8 Edit tools disabled |
| `program-editor-confirm`, `program-editor-save-error` | Unsaved changes dialog and failed save retaining edits |
| `terminal` | Util Terminal with the first letter and number pages |
| `terminal-page-2` | Both second pages with a focused command draft |
| `terminal-command-interrupted` | Unknown command outcome after disconnection, with the edited prompt retained |
| `terminal-realtime-unavailable`, `terminal-realtime-unconfirmed` | Window-level realtime failure dialogs for an unsent control and an unconfirmed control over Connection Settings |
| `terminal-acknowledged` | Command acknowledged while simulated execution is Run |
| `terminal-idle-first-letter` | Idle following Run and the first post-command keypress |
| `mdi` | New-line draft and long formatted MDI line with live work and machine readings, selected G55 and first keypad pages |
| `mdi-unavailable`, `mdi-stale`, `mdi-disconnected` | Production MDI awaiting axis metadata, retaining stale readings with a stale header, and clearing readings on disconnect |
| `mdi-page-2` | MDI line with an unsaved replacement and the second keypad pages |
| `program-edit-tools` | F8 Edit tools with Select lines available and Copy disabled before selection |
| `program-copy-failed` | Clipboard write failure with the read-only range still selected and F2 available for retry |
| `program-copy-lines`, `program-copy-during-mdi` | Copy range across an edit target and in a read-only file while MDI owns the active operation |
| `mdi-running` | MDI with Edit tools disabled, machine controls visible and execution, last sent and edit selection on separate rows |
| `mdi-running-display-on`, `mdi-running-display-off` | Highlighted MDI source with selected and executing rows and all four display toggles on and off |
| `mdi-cycle-start-unavailable`, `mdi-cycle-start-paused-running`, `mdi-cycle-start-paused-idle` | Cycle Start rejection during Hold:1 and paused dispatch during Run and Idle |
| `mdi-held` | Controller Hold with Cycle Start available and Edit tools disabled |
| `mdi-rejected` | Controller rejection identifying the failed MDI line, with Cycle Start available for retry |
| `mdi-start-blocked` | Idle controller with Cycle Start blocked by a required reset |
| `dro-extra-axis` | MDI with a confirmed fourth work coordinate available for editing |
| `dro-zero-axis`, `dro-coordinate-half`, `dro-coordinate-invalid` | Axis zeroing, midpoint preview and invalid coordinate entry in MDI |
| `dro-wcs-menu`, `dro-wcs-extended`, `dro-wcs-rejected` | MDI with reported extended choices open, confirmed extended selection and command rejection |
| `dro-live`, `dro-stale`, `dro-disconnected`, `dro-unavailable` | Standalone DRO above the MDI keypads, including square WCS tiles, six axes, retained stale readings, missing values and unavailable states |
| `connection-serial-defaults`, `connection-tcp-draft` | Serial defaults and retained TCP form |
| `connection-port-discovery-*` | Loading, empty and failed serial discovery |
| `connection-port-page-*`, `connection-port-single-page` | Six numbered device rows, paging/wrap and a partial final page; single-page bank |
| `connection-baud-page-*` | Both pages of the production common-baud selector |
| `connection-device-input`, `connection-host-input*` | Inline device entry and both QWERTY letter pages and both pages of the shared Terminal/MDI number keypad |
| `connection-port-input`, `connection-custom-baud-input` | Inline numeric entry for TCP port and custom baud |
| `connection-advanced-*` | Four grouped combinations cover every data-bit/parity/stop/flow value and both control-line levels, plus discard confirmation |
| `connection-post-connect-all-*`, `connection-post-connect-extended` | Grouped all-off/all-on choices and extended firmware query |
| `connection-*-validation`, `connection-restore-confirmation`, `connection-reset-confirmation` | Serial/TCP validation, draft restoration and explicit reset consent |
| `connection-active`, `connection-connecting`, `connection-disconnecting`, `connection-interruption-confirmation` | Live/pending lifecycle and interruption confirmation |
| `connection-disconnected-observation`, `connection-failed`, `connection-stale` | Neutral retained observations, unexpected failure and live-but-stale warning with a stale header |
| `connection-saving`, `connection-saved` | Save admission/progress and successful persistence feedback |
| `connection-post-connect-pending` | Connection form while post-connect queries are pending |
| `connection-post-connect-unsynchronized` | Connection form after a post-connect alarm |

## Screenshot coverage for UI changes

Every PR adding or changing visible UI functionality must add or update saved
Compose screenshot checkpoints for the affected UI as part of the same work.

- Cover each added or affected screen, modal/dialog and visually distinct state,
  including relevant toggle/selection values, expanded content, validation and
  confirmation states. Include alternative layouts or interactions when they
  materially change what the reviewer needs to inspect.
- Minimize the number of capture scenarios while covering those states. For
  independent toggles on one screen/dialog, prefer one capture with all toggles
  off and one with all toggles on, rather than a separate before/after pair for
  each toggle. For controls with more than two values, group remaining values
  into as few additional captures as possible. Use valid, reachable combinations;
  add specific combinations only when their interaction changes the visible UI.
- For application layout checkpoints, minimize checkpoints, not resolution
  coverage: use the shared `runAtScreenshotSizes` and explicit
  `screenshot("scenario")` calls so each checkpoint retains both [configured capture resolutions](#ci-capture-and-publication)
  and source metadata.
  Extend existing functional tests and deterministic fixtures wherever possible;
  do not introduce another harness or per-screen workflow configuration.
  Standalone diagnostic images, such as the MPG test fixture, can use
  `runAtDiagnosticScreenshotSize` to capture once at 1680×1050. This does not
  replace the two-resolution checks for the app layout.
- For [highlighted editor source](gcode-editor.md#displaying-highlighted-source),
  wait with `highlightedLine(number)` on a visible nonempty row after loading
  or editing the source and before the first capture. Do this before opening
  an overlay that hides the row. One row suffices because the editor publishes
  the whole index together. Empty buffers and plain text need no such wait.
- Keep functional assertions for individual controls and their interactions.
  Grouping controls into fewer screenshots does not reduce behavioral test
  coverage, and screenshots do not replace assertions.
- Run affected capture tests with `-PuiScreenshots`, verify that the intended
  PNGs are saved and inspect representative output for legibility and clipping.
  Review the available CI artifacts/comment. Report capture or inspection that
  could not be completed instead of claiming it was verified.
- Describe the covered screens/states and any remaining gaps in the PR. Compare
  the coverage with the UI changes before considering the work complete.

## CI capture and publication

The Linux PR and main-push jobs capture each scenario at **1024×720** and
**1680×1050**, covering the [minimum viewport](ui-layout.md#persistent-shell)
and the CNC touchscreen. Windows runs the functional tests. CI capture and
publication run on Linux.

Open the workflow run's **Artifacts** section for
`compose-ui-screenshots-<attempt>` or, if Linux tests failed after saving
some PNGs, `compose-ui-screenshots-partial-<attempt>`. Artifacts are kept
for 14 days.

Successful pushes to `main` publish a complete capture set to `pr-assets/main/`
after the Linux/Windows builds, simulator integration and screenshot-tool tests
pass. Same-repository PRs publish complete Linux captures to `pr-assets/<PR number>/`
and maintain one marked review comment. A partial/failed Linux capture stays an
artifact and cannot replace published images or comments. A push to `pr-assets`
does not trigger CI, so baseline publication cannot create a workflow loop.
Fork PRs against upstream have read-only capture jobs and artifacts only; the
write-enabled publication/comment job is skipped. No upstream write token is
passed to fork code. These rules also apply within a contributor's own fork.

Publication replaces only its target directory. Non-force Git pushes retry from
the latest tip, preserving other directories. Each PR publication attempt
generates its changed-region metadata and previews against that checkout's
main baseline, so a retry against a newer main also recomputes its differences.
Per-target workflow run/attempt
markers prevent older runs and reruns from replacing newer assets. One job-level
concurrency group covers publication and comment updates for each PR (and a
separate group for main); the comment also checks run/attempt ordering and that
the PR is still open at the captured head. The stable bot-comment marker is
`<!-- grbl-commander-ui-screenshots -->`. Repeated publication updates that comment
rather than creating another. Rerun **all jobs** to retry capture/publication.

## Screenshots in documentation

Use the published `main/` directory on the `pr-assets` branch for images
embedded in repository documentation. This keeps the links valid when a
closed PR's screenshot directory is removed.

```markdown
![Terminal at 1024×720](https://raw.githubusercontent.com/skasti/grbl-commander/pr-assets/main/terminal/1024x720.png)
```

## PR review selection

Review selection compares decoded RGBA pixels and dimensions against the main
baseline in the published asset snapshot; PNG metadata/compression do not count.
By default, [volatile content](#volatile-content) regions recorded by the PR
capture are ignored during pixel comparison.
A scenario is included if any size is **new** or **changed**, or if its recorded
capture-test source is new/modified in the PR diff (**test-modified**), even with
identical pixels. `runAtScreenshotSizes` resolves the calling Kotlin test source
before starting the Compose runner and writes `<scenario>/capture-source.txt`.
Scenario names use lowercase letters/digits separated by hyphens and belong to
one test source. Connection captures are grouped by workflow so a change to a
selector or inline editor test only selects the scenarios owned by that source
for the `test-modified` reason. Adding a scenario requires only a test checkpoint,
with no CI scenario list. Screenshots from older captures without ownership
metadata still participate in pixel comparison. Removed paths are listed without
embedding a missing image. Differences are informational and never fail the build.

Each selected scenario embeds exactly one expanded image, preferring 1024×720
(or the first available size), with all other sizes under **Other resolutions**
in a collapsed details section. Identical captures are omitted unless their test
source changed. A clean comparison produces a short no-differences comment. If
`main/` is unavailable, captures are explicitly labelled new. All captured PNGs remain
in artifacts and on `pr-assets`, independently of comment selection. Comment
image URLs use the asset commit SHA to avoid stale GitHub image caches.

For captures with recorded volatile regions, publication also generates a
diagnostic copy at `<scenario>/volatile/<width>x<height>.png` showing the
regions as translucent red rectangles with red outlines. The ordinary capture
remains unchanged. Each embedded capture with a preview has a **View volatile
regions** link, and the comment links to all published captures and previews
even when no scenario is selected. The preview shows all valid recorded
regions of that capture; captures without regions (including opt-out) have no
preview. Diagnostic copies live
outside the capture glob and cannot affect review selection.

### Changed regions

For each published PR capture, `<scenario>/<width>x<height>.changes.json`
records a `status` of `new`, `unchanged`, `changed` or
`dimensions-changed` and a list of half-open `changedBounds` rectangles in
image pixels. It uses the same decoded RGBA comparison and current-capture
volatile masks as review selection, against the main baseline in that
published asset snapshot. Connected 8×8-pixel tiles containing differing
pixels are grouped into tight bounding rectangles for inspection; a
rectangle can enclose unchanged pixels. A size change records the entire
current image as changed. New and unchanged captures have empty bounds and no preview.

If the capture has changed regions, its **View changed regions** link opens
a single comparison PNG at `<scenario>/changed/<width>x<height>.png`, with
**Before (main)** above **After (PR)**. Each screenshot retains its original
pixel dimensions, with identical red rectangles on both for same-size
captures. Outlines have four pixels of padding, clipped to the image edges,
so the differing pixels remain visible wherever possible; the recorded bounds
remain tight. If image dimensions differ, both full images are outlined without
rescaling; the metadata still records current-image coordinates. The link
uses the same immutable asset commit as the ordinary image. A selected
scenario can have links for one resolution but not another. Diagnostic links
are included wherever the respective preview exists, including scenarios
selected because their capture test was modified. A test-modified capture
with no pixel differences outside its masks has no changed-region preview.
These copies and the changes metadata are diagnostics only, not comparison inputs.

### Volatile content

Mark content whose displayed value can vary between otherwise equivalent
executions, such as a live elapsed time or an incidental diagnostic handoff
number. Do not mark an ordinary state-dependent label, coordinate or progress
indicator merely because its value can change. Prefer deterministic fixture
values where practical (for example a native file's modification timestamp).

Use `Modifier.volatileContent()` on the smallest meaningful element. When a
volatile value is part of one text element, annotate just that part without
changing the visible text or its accessibility/selection behavior:

```kotlin
val status = buildAnnotatedString {
    append("Running · Executing line 3 · ")
    appendVolatileContent("~0.055 s")
    append(" · Line 5 sent")
}
Text(status, Modifier.volatileContent(status))
```

Use stable-width formatting where natural so a volatile value does not shift
nearby status text. Program/MDI elapsed time has three fractional digits.
Terminal marks timestamps and handoff numbers, not commands, categories,
outcomes or error details.

The capture helper reads the unmerged semantics tree and collects clipped
pixel bounds at the actual rendered resolution. Inactive stacks and entries
behind the top entry are excluded. When a global dialog dims the drawn top
screen, masks from its background are only eligible outside the dialog panel;
unknown covered layers and masks intersecting the panel are excluded. It saves optional comparison
metadata as `<scenario>/<width>x<height>.comparison.json` next to each PNG.
`volatileBounds` contains half-open rectangles `[left, top, right, bottom]`
in image pixels. Inline ranges are collected per rendered line. Original PNGs
remain unchanged, including all volatile values.

The current PR capture defines the rectangles ignored in both images.
Baseline mask metadata is not used. New or moved masks take effect
immediately, and areas no longer covered by a current mask are compared
normally. A missing or invalid current sidecar falls back to ordinary pixel
comparison. Image dimensions and pixels outside the current rectangles
are always compared. A moved or enlarged mask may hide a layout change
inside its new bounds; marking the smallest meaningful region limits that
effect.

For a checkpoint that deliberately exercises predictable volatile values,
disable masking for that capture only:

```kotlin
screenshot("mdi-running")
screenshot("mdi-synthetic", maskVolatileContent = false)
```

Opt-out writes an empty rectangle list so the entire image is compared even
when the baseline has masks. Capture-source ownership, new/removed captures
and test-modified selection are independent of masking. Older published
baseline captures without comparison metadata can be compared using the
current capture's masks.

## Local screenshot tooling

For local selection/publisher regression tests (Python 3 and Pillow):

```bash
python -m pip install Pillow==12.0.0
python -m unittest discover -s .github/scripts -p 'test_*screenshots.py'
```

To generate the diagnostic previews locally from existing captures:

```bash
python .github/scripts/render_volatile_screenshots.py app-desktop/build/ui-screenshots
```

CI generates these copies before publishing complete captures to `pr-assets`.
The original capture artifacts, including partial captures and fork PR
artifacts, retain their ordinary PNGs and comparison metadata.

To generate changed-region diagnostics against a local main baseline:

```bash
python .github/scripts/render_changed_screenshots.py assets/PR_NUMBER assets/main
```

The publisher generates [changed-region metadata and previews](#changed-regions)
while preparing the PR asset snapshot, not when capturing screenshots.

To preview a comment without a token, check out a `pr-assets` commit into an
`assets` directory, and save a JSON array of modified test paths as `changed.json`:

```bash
GITHUB_REPOSITORY=OWNER/REPOSITORY GITHUB_RUN_NUMBER=RUN GITHUB_RUN_ATTEMPT=ATTEMPT \
  python .github/scripts/review_ui_screenshots.py --assets assets \
  --commit ASSET_COMMIT_SHA --pr PR_NUMBER --changed-paths changed.json > review.md
```

RUN/ATTEMPT must match the selected PR directory's `.workflow-run`. For PR
review links, use the immutable asset commit and actual PR number:

```markdown
![Terminal at 1024×720](https://raw.githubusercontent.com/OWNER/REPOSITORY/ASSET_COMMIT_SHA/PR_NUMBER/terminal/1024x720.png)
```

Published images persist after PR closure. Maintainers can remove a closed PR's
directory with a normal commit when its links are no longer needed. GitHub's PR
files API supplies ownership changes (at most 3,000 files); pixel selection still
works independently for larger PRs. Very large comments link secondary resolutions
instead of embedding them; if the expanded content itself exceeds GitHub's limit,
the comment links the full capture set. Capture rendering can vary with platform
and dependency versions. A live fork run is needed to verify the artifact-only path end to end.
