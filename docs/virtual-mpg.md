# Virtual MPG wheel

The virtual manual pulse generator (MPG) is a desktop input control. It reports
signed whole ticks and the gesture lifecycle to its caller. It does not select
an axis, establish a machine feed or send controller commands.

Clockwise movement produces positive ticks; counter-clockwise movement
produces negative ticks. Pressing the wheel alone does nothing. The tangential
part of the pointer movement establishes direction. Total distance travelled
along successive pointer segments determines tick count once direction is
established; it is not scaled by radius or pointer speed. The wheel retains
fractional travel between samples in the same gesture.

Radial or ambiguous travel retains the established direction. Clear opposite
movement must accumulate before the direction reverses. Travel that is only
used to establish or reverse direction is not replayed. A segment that passes
through the centre dead zone cannot produce a burst of ticks or switch sign.
The initial direction and reversal thresholds and centre dead zone are tuning
parameters, not compatibility requirements.
