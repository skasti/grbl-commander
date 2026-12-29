# Machine settings

The [GRBL session](grbl-session.md) exposes controller settings through
`MachineSession.machineSettings`. Each `MachineSetting` represents one
numeric ID and keeps its value, name and metadata together.

## Observing settings

`MachineSettings` exposes a stable, read-only `StateFlow<MachineSetting>`
per numeric ID. Collect `settings[110]` for changes or read its current
`MachineSetting` through `settings[110].value`. Before the first report,
the flow holds the requested ID with unknown fields. Equal reports and
updates to other IDs do not trigger a new emission. A slow collector
can skip intermediate values.

`settings.snapshot()` returns an immutable map of reported settings.
Looking up an ID does not mark it as reported. Clearing the observations
returns existing flows to unknown and empties subsequent snapshots.

## Setting values

The value parser accepts a single `$<id>=<value>` line from a settings list
(`$$` or `$+`) or an individual read. The ID consists of ASCII digits and
must fit a nonnegative Kotlin `Int`. Unknown IDs are accepted. The parser
preserves everything after the first equals sign, including whitespace,
further equals signs and numeric formatting. An empty string, `"0"` and
`"N/A"` are distinct reported strings. A null field means unknown.
Value reports supply neither `MachineSetting.name` nor `MachineSetting.description`.

Each valid report replaces the value for its ID. Malformed records and
unrelated lines leave observations intact. Updates and clearing the
collection leave earlier snapshots unchanged.

## Session lifetime and refresh

`MachineSession.machineSettings` is stable for the lifetime of a session.
Reading, collecting and taking snapshots perform no I/O. On termination,
existing flows return to unknown. A replacement session has independent
flows, so collectors of the old session cannot see the new machine's values.
The session observes incoming information lines as they arrive, including
Terminal replies and unsolicited reports. A report remains part of the
normal command response. Interleaved status reports and the final `ok` or
`error` retain their usual roles. A partial or rejected query keeps any
values already observed and leaves unreported IDs unchanged.

An outgoing assignment and its acknowledgment do not establish the stored
value. Use an ordinary setting read to refresh it. Observations survive
soft reset and startup banners on the same connection. They represent the
last reported values and can be stale. Session termination clears the
collection, and each replacement session starts empty.

## Setting metadata

`$ES` enumerates machine-readable settings. Extended build information
advertises enumeration through `NEWOPT:ENUMS` (`OptionKey.EnumerationCommands`).
The session observes incoming records regardless of whether it has seen
the capability. Looking up a setting does not send `$ES`.

Both pinned builds emit the same layout. See grblHAL Core `23bf875`
([command](https://github.com/grblHAL/core/blob/23bf87570365a8daa33a735a98d42808a3266dbb/system.c#L1032),
[capability](https://github.com/grblHAL/core/blob/23bf87570365a8daa33a735a98d42808a3266dbb/report.c#L1014-L1032),
[record](https://github.com/grblHAL/core/blob/23bf87570365a8daa33a735a98d42808a3266dbb/report.c#L1832-L1859))
and FlexiHAL `e22aa46`
([command](https://github.com/skasti/grblHal-core/blob/e22aa46c0839e2990cc822bd888d8df9fe0fb0a2/system.c#L916),
[capability](https://github.com/skasti/grblHal-core/blob/e22aa46c0839e2990cc822bd888d8df9fe0fb0a2/report.c#L943-L960),
[record](https://github.com/skasti/grblHal-core/blob/e22aa46c0839e2990cc822bd888d8df9fe0fb0a2/report.c#L1652-L1679)).

```text
[SETTING:id|group|name|unit|type|format|min|max|reboot_required|allow_null]
```

The ID selects the same flow as a value report. A valid metadata record
replaces `MachineSetting.name` and `MachineSetting.metadata` together.
The value and description are independent. A subsequent value report
preserves the metadata. The first record of either kind creates a snapshot
entry even if the other kind has never arrived.

| Field | Interpretation |
| --- | --- |
| `group` | Numeric `groupId` |
| `unit`, `format`, `min`, `max` | Original text in `unit`, `format`, `minValue` and `maxValue`, including list choices and numeric precision |
| `type` | Numeric `dataTypeCode` preserved even when `dataType` is unknown |
| `reboot_required`, `allow_null` | Nullable `rebootRequired` and `allowNull` flags, with 0 for false and 1 for true |

The external codes 0–9 represent Boolean, bitfield, extended bitfield,
radio buttons, axis mask, integer, decimal, string, password and IPv4.
Firmware exposes internal 8- and 16-bit integers as code 5. See
[Core types](https://github.com/grblHAL/core/blob/23bf87570365a8daa33a735a98d42808a3266dbb/settings.h#L1016-L1029) and
[conversion](https://github.com/grblHAL/core/blob/23bf87570365a8daa33a735a98d42808a3266dbb/settings.c#L3363-L3377), and
[FlexiHAL types](https://github.com/skasti/grblHal-core/blob/e22aa46c0839e2990cc822bd888d8df9fe0fb0a2/settings.h#L912-L925) and
[conversion](https://github.com/skasti/grblHal-core/blob/e22aa46c0839e2990cc822bd888d8df9fe0fb0a2/settings.c#L2705-L2719).

The parser requires the first eight positions, accepts either or both
trailing flags as empty, and permits omission from the end as in
[ioSender](https://github.com/terjeio/ioSender/blob/de79d40036b06b7139659584e6b54530dd2bb10f/CNC%20Core/CNC%20Core/Grbl.cs#L2901-L2917).
Empty metadata fields are unknown. Extra trailing fields are ignored.
Invalid framing, IDs, nonempty group or type codes outside the nonnegative
decimal Int range, or invalid flags discard the record without changing
observations. Human-readable and CSV listings are outside this parser.

## Setting descriptions

`$SED=<id>` requests help text for one setting. Extended build information
advertises the command through `NEWOPT:SED` (`OptionKey.SettingDescriptions`).
The session passively collects `[SETTINGDESCR:<id>|<text>]` information
lines. Neither a lookup nor collection of a flow sends a request.

The reported ID selects the flow, even for unsolicited records or when
the value and metadata have yet to arrive. The first pipe separates the
ID from the text. Only the final closing bracket is framing. Literal
`\n` sequences become line feeds, including any paragraph break before
the firmware's hard reset note. All other text is preserved. The original
line remains intact in the command response.

A valid record replaces only `MachineSetting.description`. An empty payload
sets it to null. Malformed records and acknowledgments without a record
leave observations unchanged. Both builds can acknowledge a request for
a hidden or missing setting without sending a description.

- grblHAL Core `23bf875` registers the [command](https://github.com/grblHAL/core/blob/23bf87570365a8daa33a735a98d42808a3266dbb/system.c#L978)
  and advertises [SED](https://github.com/grblHAL/core/blob/23bf87570365a8daa33a735a98d42808a3266dbb/report.c#L1093).
  See [response framing](https://github.com/grblHAL/core/blob/23bf87570365a8daa33a735a98d42808a3266dbb/report.c#L2097-L2120) and the
  [escaped reset note](https://github.com/grblHAL/core/blob/23bf87570365a8daa33a735a98d42808a3266dbb/settings.h#L43).
- FlexiHAL `e22aa46` can omit both the [command](https://github.com/skasti/grblHal-core/blob/e22aa46c0839e2990cc822bd888d8df9fe0fb0a2/system.c#L851-L853)
  and [SED flag](https://github.com/skasti/grblHal-core/blob/e22aa46c0839e2990cc822bd888d8df9fe0fb0a2/report.c#L1006-L1008) with `NO_SETTINGS_DESCRIPTIONS`.
  See [response framing](https://github.com/skasti/grblHal-core/blob/e22aa46c0839e2990cc822bd888d8df9fe0fb0a2/report.c#L1922-L1948) and the
  [escaped reset note](https://github.com/skasti/grblHal-core/blob/e22aa46c0839e2990cc822bd888d8df9fe0fb0a2/settings.h#L42).
