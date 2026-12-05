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
slot. Call `folder()` again to refresh root metadata.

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

The Program File Explorer and the controller backend are planned consumers of
this contract. See [programs, macros and tools](programs-macros-tools.md).
