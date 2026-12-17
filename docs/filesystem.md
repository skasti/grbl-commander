# Program filesystem

The `no.grblcommander.filesystem` package in infrastructure owns the shared
filesystem contract. A root is a `Folder` with no parent. Children refer to
their immediate parent folder, and the selected `File` is the handle used for
file operations. Consumers navigate by listing and following parents. Each
backend interprets names and locations.

`Folder.list()` returns immediate files and folders. `Folder.createFile()`
creates a file with the supplied bytes, which default to empty.
`Folder.createFolder()` creates an empty subfolder. Both create a direct child
and fail if an entry already exists with that name. `File.load()` reads the
contents exposed by the backend, including any [controller text
conversion](#controller-text-programs). `save()` replaces an existing file's
contents, and `delete()` removes the file. Operations suspend and report failures as exceptions. A successful
empty listing describes an accessible folder with no visible entries.
Implementations can reject operations they do not support.

File metadata includes the complete name, a lowercase extension without the
dot, and observed byte size as a `Long`. Modification time is optional.
Permissions describe list/load, child creation or file replacement, and file
deletion. Folder delete permission is always false. Permissions and metadata
describe observations when a handle was obtained. The operation itself
establishes the result.

## Native directories

`NativeRootSettings` in core loads and saves up to three labeled native roots
in stable slots 1 through 3. Load returns the saved configurations. Load and
save validate the slots, labels and native path syntax without accessing the
configured directories. Core stores `native-roots.json` in the
[per-user directory](architecture.md#desktop-configuration). For example,

```json
{
  "version": 1,
  "roots": [
    { "slot": 3, "label": "USB", "directory": "/media/usb" }
  ]
}
```

Startup creates a missing file with slots 1 through 3, even if Program is
never opened. Fill in both `label` and `directory` for each desired slot.
Two empty strings leave the slot unused. A partially filled slot is invalid.
On Windows, escape backslashes in JSON (for example, `"C:\\CNC\\Programs"`).

Slots are unique and may have gaps. Supply a nonblank label and an absolute
path for the host platform. A missing file or empty array yields no roots.
Invalid records and storage failures propagate to the caller.

Call `NativeRootConfiguration.folder()` to resolve a configured root and
observe its metadata. The returned folder uses the configured label for its
name, including when the directory is unavailable. Call `folder()` again to
refresh permissions. Listing a folder leaves its metadata unchanged.

The native adapter runs JVM file I/O off the UI thread. It exposes regular
files and directories and omits descendant symbolic links, junctions and
special files. Names are interpreted by the host filesystem. A native
extension comes after the last dot, with a leading dot alone treated as part of
an extensionless name. File and folder creation accept a single entry name
and use exclusive creation. Save opens an existing regular file for
replacement.

The configured path must be absolute. Its first successful resolution binds a
handle to the canonical root. Operations revalidate the root, check its
identity when the provider supplies it, and check each descendant component
before access. A configured root may itself resolve through a link. A bound
handle rejects a retargeted root and operations never intentionally follow
descendant links. Checks and operations are separate JVM calls. The adapter
assumes an operator-configured root on a trusted host and cannot guarantee
confinement against hostile concurrent changes to the directory hierarchy.
The OS enforces access, including ACLs and deletion rules, when an operation
runs.

## grblHAL controller storage

`Controller.discoverStorage()` returns session-bound `Folder` roots. In
`filesystem.grbl`, `GrblFolder` and `GrblFile` delegate I/O to their
`GrblFileSystem`, which coordinates the listing and transfer providers
on the application's machine session. Each `list()` returns immediate children of
the selected folder. Returned handles keep their immediate parent and retain
the observed name and byte size. grblHAL's listing has no modification time.
A file with an `UNUSABLE` marker still appears by its reported name.

| Observed plugin | Root discovery | Directory listings | Transfer candidates |
| --- | --- | --- | --- |
| `FS stream` | `$FI` reports existing VFS mounts, for example FatFs, LittleFS or PosixFs | `$PWD` reports the working directory, `$CWD=<path>` selects a folder, and argument-free `$F+` lists all visible file types | v1.17 reads text via `$F<=`. With `YM`, prefer `$YUP` on FatFs and LittleFS and allow writes on FatFs. |
| `SDCARD` | An accepted argument-free `$F+` establishes a candidate SD root at `/` | Recursive file paths are filtered to the selected subtree and grouped into immediate children | Read text programs via `$F<=` on v1.13. Create and replace with `YM` on v1.13 and v1.14. |

At the [end of connection setup](controller.md#session-and-execution-ownership),
`GrblFileSystem` selects one listing provider by plugin name from a snapshot
of [session observations](grbl-session.md#firmware-information).
It prefers `FS stream` if both names appear. An unfamiliar version can
browse if the commands and replies match the listing protocol. The `SD`,
`FS` and `YM` options alone cannot identify that protocol. Without a
recognized listing provider the Controller folder is unavailable. If plugin
information is missing, enable extended firmware information in post-connect
settings and reconnect. Discovery sends no build-information query and
does not mount media.

The same snapshot selects the available readers and at most one writer.
Each file keeps the first compatible reader selected during listing or
creation. A failed YModem transfer never triggers a second transfer.
Later firmware reports do not change these providers. Listing providers
return root paths. Folders and files use ordinary paths throughout the
hierarchy. A missing transfer provider leaves browsing available.

With `FS stream`, the firmware's `$650` bit 2 selects hierarchical listing.
The adapter accepts absolute paths and directory records with size `-1`, and
relative hierarchical entries below the root. It ignores the firmware's
parent marker and derives subfolders from recursive paths. Browsing leaves
the setting as configured. Recursive replies can omit empty, hidden, deep or
overlong entries. The legacy SD plugin can also acknowledge an empty report
when its VFS supplies no open-directory error. Such a reply cannot establish
whether the card is empty or unavailable. An explicit command rejection,
malformed report, or unavailable session fails the request.

The backend uses the bound session's ordinary command admission and response
correlation. Status polling uses the usual session path. The filesystem
coordinates its own requests that share firmware CWD through navigation,
listing and restoration. Terminal commands and independent clients can still
change the working directory. Navigation requires a directory that the
firmware can restore, which can exclude the VFS placeholder `/` on builds
with only non-root mounts. Paths that cannot be encoded as a single ordinary
command are unavailable for navigation. Reset, transport loss or loss of
command correlation can prevent restoration.

Folder read permission describes the ability to list. The backend sends
argument-free listing commands because arguments can start execution. The
session-bound **Controller** folder lists mounted roots and disallows
creation. Mounted folders and files advertise the supported transfer
directions for their plugin, mount and encodable paths. Listing a folder,
opening or saving a file and creating a child use the permissions recorded
on the handle. A denied file operation fails with `UNSUPPORTED` before
controller I/O. Creation also validates the new name and destination path.
Directory creation and deletion are unavailable. Program uses **Controller** as a
[File Explorer source](programs-macros-tools.md#program-file-explorer).

### Controller text programs

`TextFileReader` sends `$F<=<path>` under an [exclusive lease](grbl-session.md#exclusive-transport-leases).
It returns the received bytes up to the `ok\r\n` suffix, even when the
acknowledgment follows the last instruction directly. It does not request
another listing or compare the dump with the listed size.

[SDCARD v1.13](https://github.com/grblHAL/Plugin_SD_card/blob/0000e2e3105ed2502b392d34084695847467c925/sdcard.c#L711-L738)
can emit a final line without a terminator. [FS stream v1.17 in the simulator](https://github.com/grblHAL/Plugin_SD_card/blob/4bed4683e70333d63c47d03a4068b9d202e93c66/fs_stream.c#L660-L689)
normalizes line endings to CRLF and adds a final terminator. The editor
receives these converted endings. Use dumps only for text programs on a
quiet stream. Firmware can drop NUL or stop at 0xFF. If a read ends with
literal `ok\r\n` inside the program, the reader can mistake it for completion,
return a truncated program and leave trailing bytes on the stream.

Each incoming chunk restarts the 400 ms inactivity timeout. Silence without
the suffix fails the load. On cancellation, cleanup continues looking for
the suffix under the same lease and deadline. If framing remains uncertain,
the reader closes the session before ordinary commands can resume.

### YModem file transfers

`File.load()` returns the file's bytes. `Folder.createFile()` and `File.save()`
send bytes to FatFs using the receiver implemented by the plugins above.
Reads depend on the controller accepting `$YUP` and opening the file. The
inspected PosixFs adapter returns item counts to YModem where it expects byte
counts, which can corrupt file content. Other mount types require
verification before enabling YModem transfers.

For `FS stream`, the YModem providers use the longest complete path prefix
from the latest successful `$FI` root discovery. For example, `/jobs` covers
`/jobs/part.nc` but excludes `/jobs-old/part.nc`. Only root discovery
requests `$FI`. Rediscovery updates the mapping for new handles. Existing
handles keep their permissions. If media or mounts change, the same path
can resolve to another volume. Rediscover roots and reopen the file before
writing in that case. Legacy SDCARD uses a single root.

For writes the provider checks the current listing, compares FatFs names case-insensitively and rejects a listed
create destination or a save destination without a listed file. Callers
obtain operator approval before invoking a controller overwrite. Transfer
paths use ASCII. The legacy receiver accepts at most 31 bytes for the complete
destination path.

For `FS stream v1.17`, creation requires the candidate's absolute path to fit
in the firmware's 80-byte listing buffer. The check allows for a ten-digit
existing file size, the `|UNUSABLE` marker when applicable, CRLF and the
terminating NUL. It uses the recursive listing format, which includes the full
directory path. An otherwise valid name can therefore be too long to create
in a nested directory. A replacement still requires a listed file.

The filesystem coordinates its own directory access throughout preparation
and transfer. Any listing-related CWD change is restored before leasing.
Absolute paths identify transfer targets. Listings omit some entries and
do not report FatFs aliases. Independent clients can change the filesystem
between the listing and a write. Accepting block zero can create or truncate
the file immediately. A failed or interrupted write can leave an empty or
partial file. Protocol completion confirms the exchange. Durability and
atomic replacement are outside the firmware contract.

The `filesystem.grbl.ymodem` package contains `YModemReader`, `YModemWriter`
and their shared protocol implementation, `GrblYModem`. Each `GrblFileSystem`
owns one `GrblYModem` bound to the same session.
After filesystem preparation, `GrblYModem` borrows and returns the
[exclusive transport lease](grbl-session.md#exclusive-transport-leases).
It checks that the preparation's command epoch was current at handover. A
rejected lease or expired preparation fails before any transfer bytes are sent.
For reads the lease includes `$YUP`, its reply,
the CRC request, validated sequence numbers and CRCs, the advertised byte
count and the final EOT acknowledgment. The firmware advances after each
ACK and can send an extra padding block when the VFS discovers EOF on a
subsequent read. For writes the host initiates with binary block zero,
waits for ACK and C, sends data blocks, then consumes the receiver's final
ACK and C after EOT. An empty write sends block zero and EOT without any
data packets. Each exchange ends before subsequent ordinary filesystem
commands. An uncertain outcome does not trigger a new write.

On an incomplete exchange with unknown framing, `GrblYModem` stops
sending bytes and holds the lease while draining transfer output for the
inspected plugins' inactivity timeout, with a 12-second recovery window.
Firmware phases differ in when they recognize CAN. The recovery window
does not verify framing on other firmware builds. Session disposal revokes
the lease. Ordinary polling and software realtime commands are unavailable
while the transfer holds the lease. Use the independent physical emergency
stop in an emergency.

Deterministic byte-stream fixtures cover both dialects, including empty
files, a 100,000-line read, failure and handover. Installed firmware and
storage compatibility require separate hardware verification.

Protocol references are the [FS stream plugin at `5f269327`](https://github.com/grblHAL/Plugin_SD_card/blob/5f269327179404a2293a0a8d5e25998b9a68877e/fs_stream.c),
[grblHAL VFS at `977ba560`](https://github.com/grblHAL/core/blob/977ba560ee0742a86615e58f0330b19a3f828f00/vfs.c),
[SDCARD v1.13 at `0000e2e3`](https://github.com/grblHAL/Plugin_SD_card/blob/0000e2e3105ed2502b392d34084695847467c925/sdcard.c),
[SDCARD v1.14 at `80087b68`](https://github.com/grblHAL/Plugin_SD_card/blob/80087b688fd06c7dfdd8f79b07cbc35ae9bb68fa/sdcard.c)
and the [FlexiHAL VFS compatibility reference at `e22aa46c`](https://github.com/skasti/grblHal-core/blob/e22aa46c0839e2990cc822bd888d8df9fe0fb0a2/vfs.c).
Transfer framing and timeout behavior come from [YModem at `5f269327`](https://github.com/grblHAL/Plugin_SD_card/blob/5f269327179404a2293a0a8d5e25998b9a68877e/ymodem.c)
and [YModem at `80087b68`](https://github.com/grblHAL/Plugin_SD_card/blob/80087b688fd06c7dfdd8f79b07cbc35ae9bb68fa/ymodem.c).
See the [FatFs](https://github.com/grblHAL/Plugin_SD_card/blob/5f269327179404a2293a0a8d5e25998b9a68877e/fs_fatfs.c),
[LittleFS](https://github.com/grblHAL/Plugin_SD_card/blob/5f269327179404a2293a0a8d5e25998b9a68877e/fs_littlefs.c)
and [PosixFs](https://github.com/grblHAL/Simulator/blob/69ca5198e1697c026049ee74c7d6a124f6d34846/src/fs_posix.c)
adapters for mount behavior. These references do not identify the plugin installed on a particular controller.
