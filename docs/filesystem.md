# Program filesystem

The `no.grblcommander.filesystem` package in infrastructure owns the shared
filesystem contract. A root is a `Folder` with no parent. Children refer to
their immediate parent folder, and the selected `File` is the handle used for
file operations. Consumers navigate by listing and following parents. Each
backend interprets names and locations.

`Folder.list()` returns immediate files and folders. `Folder.createFile()`
creates a file with the supplied bytes, which default to empty.
`Folder.createFolder()` creates an empty subfolder. Both create a direct child
and fail if an entry already exists with that name. `File.load()` reads all
bytes, `save()` replaces an existing file's contents, and `delete()` removes
the file. Operations suspend and report failures as exceptions. A successful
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
configured directories. Infrastructure's `configuration.NativeRootPreferences`
stores the complete configuration as an opaque versioned record in JVM per-user
preferences at node `no/grblcommander/filesystem`, key `native-roots`, subject
to the JVM preferences value size limit. An empty configuration has no roots.

Call `NativeRootConfiguration.folder()` to resolve a configured root and
observe its metadata. An unavailable directory retains its saved label and
slot. Call `folder()` again to refresh root metadata. A caller that needs a
named handle before accessing a root can use `nativeRootHandle(directory, name)`.
The first filesystem operation resolves the directory.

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

`Controller.discoverStorage()` returns session-bound `Folder` roots. The
backend in `filesystem.grbl` implements listing and metadata through the same
session used by the application. Each `list()` returns immediate children of
the selected folder. Returned handles keep their immediate parent and retain
the observed name and byte size. grblHAL's listing has no modification time.
A file with an `UNUSABLE` marker still appears by its reported name.

| Observed plugin | Root discovery | Directory listings |
| --- | --- | --- |
| `FS stream v1.17` | `$FI` reports existing VFS mounts, for example FatFs, LittleFS or PosixFs | `$PWD` reports the working directory, `$CWD=<path>` selects a folder, and argument-free `$F+` lists all visible file types |
| `SDCARD v1.14` | An accepted argument-free `$F+` establishes a candidate SD root at `/` | Recursive file paths are filtered to the selected subtree and grouped into immediate children |

Selection uses [passive firmware observations](grbl-session.md#firmware-information).
The `SD`, `FS` and `YM` options are hints and may vary by build. The adapter
requires a recognized plugin and version and observes actual command replies
independently. Use the post-connect extended firmware query if the session
lacks a plugin observation. Discovery sends no build-information query and
does not mount media.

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

Folder read permission describes the ability to list. File reads, writes,
deletes and child creation are unavailable and raise `NotImplementedError`.
The backend does not send listing commands with arguments, which can start
execution on the firmware. The session-bound **Controller** folder lists
mounted roots as its children. Program uses it as a
[File Explorer source](programs-macros-tools.md#program-file-explorer).

Protocol references are the [FS stream plugin at `5f269327`](https://github.com/grblHAL/Plugin_SD_card/blob/5f269327179404a2293a0a8d5e25998b9a68877e/fs_stream.c),
[grblHAL VFS at `977ba560`](https://github.com/grblHAL/core/blob/977ba560ee0742a86615e58f0330b19a3f828f00/vfs.c),
[legacy SD plugin at `80087b68`](https://github.com/grblHAL/Plugin_SD_card/blob/80087b688fd06c7dfdd8f79b07cbc35ae9bb68fa/sdcard.c)
and the [FlexiHAL VFS compatibility reference at `e22aa46c`](https://github.com/skasti/grblHal-core/blob/e22aa46c0839e2990cc822bd888d8df9fe0fb0a2/vfs.c).
Those references do not identify the plugin installed on a particular controller.
