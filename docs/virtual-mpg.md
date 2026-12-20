# Virtual MPG wheel

The virtual manual pulse generator (MPG) is a desktop input control. It reports
signed whole ticks, pointer movement and the gesture lifecycle to its caller.
It does not select an axis, establish a machine feed or send controller commands.

Clockwise movement produces positive ticks; counter-clockwise movement
produces negative ticks. Pressing the wheel alone does nothing. The tangential
part of the pointer movement establishes direction. Total distance travelled
along successive pointer segments determines tick count once direction is
established. Each tick covers 1/40 of the circumference traced by the centre
of the black handle, using the wheel size at press time. The pointer's own
radius and speed do not change this distance. The wheel retains
fractional travel between samples in the same gesture.

Radial or ambiguous travel retains the established direction. Clear opposite
movement must accumulate before the direction reverses. Travel that is only
used to establish or reverse direction is not replayed. Movement through or
very near the centre does not establish or reverse direction. If a direction
is already established, the entire centre-crossing segment counts towards
ticks in that direction, including fractional distance. The direction
thresholds and the radius used to exclude ambiguous direction samples are
tuning parameters, not compatibility requirements.

The first touch or primary mouse button owns the gesture until release or
cancellation, including after it leaves the visible wheel. Other contacts do
not generate ticks or take over. Each position change from the owning pointer
reports movement before any ticks from that sample, including travel shorter
than one tick. A stationary contact produces no movement event. The wheel
reports the owning pointer on press and clears it on release,
cancellation, or if it is disabled or removed. Visual rotation follows emitted
ticks rather than the pointer's angle. Manual uses this lifecycle to request
[exclusive pointer input](screen-stack.md#exclusive-pointer-input) and keeps its
axis and increment fixed for the gesture. Session or command-epoch changes
invalidate the gesture. Routine status reports within the same session and
command epoch leave the drag and wheel position intact while the selected
axis remains available. Controller dispatch is a separate responsibility.

## Record a pointer trace

Run `gradle :app-desktop:runMpgFixture` from the repository root with the
[build prerequisites](testing.md#prerequisites), or run the `MpgFixture.kt` main
function from the desktop test sources in the IDE. This window never creates a
controller. Drag on the wheel with touch or the held primary mouse button. The
fixture plots the accepted pointer path and the locations at which the wheel
reported ticks. One amber marker can represent several ticks from the same sample.
The signed count and plotted trace are for the most recent drag.

After releasing, select **Save trace…** and choose a new file. The UTF-8 CSV
contains just the most recent gesture, in order:

```csv
elapsed_ms,x_dp,y_dp
0,80.0,0.0
120,80.0,24.0
200,80.0,24.0
440,152.0,24.0
```

Time is in milliseconds since the press, and coordinates are logical pixels
(dp) relative to the wheel centre, with positive Y down. Repeated locations
with different timestamps can describe a hold. The recorded trace stops at the
last held position; a release at a later time adds a stationary sample.

## Replay and check

`parseMpgTrace` loads the same CSV format in desktop tests. Pass the trace to
`replayMpgTrace` on the wheel's semantics node and choose mouse or touch.
Without a sampling interval, replay preserves the captured positions and
timestamps. For sparse hand-written waypoints, pass `stepMillis` to insert
linear samples while preserving every original waypoint. Keep expected ticks
or timing in the test, separate from the input file.

```sh
gradle :app-desktop:test -PuiScreenshots --tests '*Mpg*Test'
```

The normal desktop CI tasks check signed counts and compare tick timestamps
on simulated event time, with a one-sample tolerance and a small margin for
direction acquisition. They cover a 96 dp path with a stationary hold,
sustained reversal, and several ticks arriving in a single input event.
Three longer sweeps in `app-desktop/src/test/resources/mpg-traces` exercise
irregular arcs, changes in speed and radius, a pause, and a drag outside the
wheel. `reference-hand-drawn.csv` traces the shape of a hand-drawn reference
image; its timestamps are synthetic. The other two sweeps are synthetic
mouse and touch examples.
Each replay case runs once per desktop job, whether or not capture is enabled.
The Linux screenshot job saves one [1680×1050](ui-screenshots.md#screenshot-coverage-for-ui-changes)
collage at `app-desktop/build/ui-screenshots/virtual-mpg-replay-collage/1680x1050.png`.
It shows all eight paths and their measured tick timestamps from the same
replays used for the assertions; taking the screenshot does not replay them again.
For longer sweeps, a time strip shows all measured event times across the
gesture, including pauses; negative ticks are below the line.
These tests do not measure actual OS event delivery, latency, or how the wheel
feels on a physical touchscreen.
