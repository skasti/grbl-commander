package no.grblcommander.filesystem.grbl

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import no.grblcommander.filesystem.File
import no.grblcommander.filesystem.FileExtension
import no.grblcommander.filesystem.FileSystemEntry
import no.grblcommander.filesystem.Folder
import no.grblcommander.filesystem.Permissions
import no.grblcommander.filesystem.grbl.GrblStorageException.Kind
import no.grblcommander.machine.firmware.FirmwareInfo
import no.grblcommander.machine.firmware.FirmwarePlugin
import no.grblcommander.machine.firmware.OptionKey
import no.grblcommander.machine.protocol.GrblProtocol
import no.grblcommander.machine.session.CommandCorrelationException
import no.grblcommander.machine.session.MachineSession

private const val LEGACY_YMODEM_PATH_LENGTH = 31 // Space for a NUL in the firmware's 32-byte field.
private const val VFS_YMODEM_PATH_LENGTH = 1012 // A 1 KiB block zero also holds the length and two NULs.

private fun unsupportedStorage(info: FirmwareInfo): Nothing {
    val plugins = info.plugins.orEmpty()
    val reason = if (plugins.isEmpty()) {
        "No plugin information observed. Enable extended firmware information and reconnect."
    } else {
        "No recognized storage plugin among ${plugins.joinToString { it.name }}."
    }
    val options = listOf(OptionKey.SDCard, OptionKey.FileSystem, OptionKey.YModem)
        .filter(info::enabled).mapNotNull(OptionKey::code)
    val observed = options.joinToString().ifEmpty { "none" }
    throw GrblStorageException(
        Kind.UNSUPPORTED,
        "$reason Storage options: $observed.",
    )
}

/** Filesystem handles and directory navigation for a single machine session. */
class GrblFileSystem(private val session: MachineSession) {
    private val directoryAccess = Mutex()
    private val ymodem = GrblYModem(session)

    private val info = session.firmwareInfo
    private val plugin = info.plugins.orEmpty().let { plugins ->
        plugins.find { it.name == "FS stream" } ?: plugins.find { it.name == "SDCARD" }
    } ?: unsupportedStorage(info)
    private val lister = getLister(plugin)
    private val fileReader = getReader(plugin)
    private val fileWriter = getWriter(plugin)

    private fun getLister(plugin: FirmwarePlugin): ListProvider =
        if (plugin.name == "FS stream") VfsListing() else SdListing()

    private fun getReader(plugin: FirmwarePlugin): FileReader? =
        if (info.enabled(OptionKey.YModem) && plugin == FirmwarePlugin("FS stream", "1.17")) YModemReader() else null

    private fun getWriter(plugin: FirmwarePlugin): FileWriter? {
        if (!info.enabled(OptionKey.YModem)) return null
        return when (plugin) {
            FirmwarePlugin("FS stream", "1.17") -> YModemWriter(VFS_YMODEM_PATH_LENGTH)
            FirmwarePlugin("SDCARD", "1.13"), FirmwarePlugin("SDCARD", "1.14") -> YModemWriter(LEGACY_YMODEM_PATH_LENGTH)
            else -> null
        }
    }

    val root: Folder = object : Folder {
        override val name = "Controller"
        override val folder = null
        override val modifiedAt = null
        override val permissions = Permissions(read = true, write = false, delete = false)

        override suspend fun list(): List<Folder> = discoverRoots(parent = this)

        override suspend fun createFile(name: String, content: ByteArray): File =
            throw NotImplementedError("The Controller folder only lists mounted volumes")

        override suspend fun createFolder(name: String): Folder =
            throw NotImplementedError("Creating controller folders is not implemented")
    }

    suspend fun discoverRoots(): List<Folder> = discoverRoots(parent = null)

    private suspend fun discoverRoots(parent: Folder?): List<Folder> = directoryAccess.withLock {
        val epoch = session.normalCommandEpoch
        val paths = lister.mounts(epoch)
        val hasMountedRoot = paths.any { it.path == "/" }
        paths.map { mount -> GrblFolder(mount.path, mount.path, parent, mount, hasMountedRoot) }
    }

    private interface ListProvider {
        suspend fun mounts(epoch: Long): List<GrblStorageReports.Mount>
        fun supports(path: String): Boolean
        suspend fun list(folder: GrblFolder, epoch: Long): List<FileSystemEntry>
    }

    private inner class VfsListing : ListProvider {
        override suspend fun mounts(epoch: Long) = GrblStorageReports.mounts(session.request("\$FI", epoch))
        override fun supports(path: String) = directoryPathSupported(path)

        private suspend fun readEntries(epoch: Long) = GrblStorageReports.entries(session.request("\$F+", epoch))

        override suspend fun list(folder: GrblFolder, epoch: Long): List<FileSystemEntry> {
            val target = folder.path
            val original = workingDirectory(epoch)
            if (target == original) return children(folder, original, readEntries(epoch))

            val change = directoryCommand(target)
            val restore = directoryCommand(original)
            // On current VFS builds "/" can be a hidden placeholder which rejects $CWD.
            // Confirm that it can be restored before leaving it when no mount at "/" was reported.
            if (original == "/" && !folder.hasMountedRoot) session.request(restore, epoch)
            currentCoroutineContext().ensureActive()

            var restoreRequired = false
            var failure: Throwable? = null
            try {
                // Settle each admitted exchange without abandoning its acknowledgment. Cancellation
                // can then restore CWD in the same epoch before another listing enters.
                withContext(NonCancellable) {
                    val reply = session.executeLine(
                        change, epoch,
                        onUncertainWrite = { restoreRequired = true },
                        onSent = { restoreRequired = true },
                    )
                    reply.errorCode?.let { code ->
                        if (code == 3 || code == 53) restoreRequired = false
                        reject(change, code)
                    }
                }
                currentCoroutineContext().ensureActive()
                val cwd = withContext(NonCancellable) { workingDirectory(epoch) }
                currentCoroutineContext().ensureActive()
                val entries = withContext(NonCancellable) { readEntries(epoch) }
                currentCoroutineContext().ensureActive()
                return children(folder, cwd, entries)
            } catch (error: Throwable) {
                failure = error
                throw error
            } finally {
                if (restoreRequired) {
                    try {
                        if (session.normalCommandEpoch != epoch) {
                            throw CommandCorrelationException("The directory change belongs to an expired command epoch")
                        }
                        withContext(NonCancellable) { session.request(restore, epoch) }
                    } catch (error: Exception) {
                        val restoreFailure = GrblStorageException(
                            Kind.RESTORE_FAILED, "Could not restore controller working directory to $original", cause = error,
                        )
                        if (failure == null) throw restoreFailure
                        failure.addSuppressed(restoreFailure)
                    }
                }
            }
        }

        private suspend fun workingDirectory(epoch: Long) = GrblStorageReports.workingDirectory(session.request("\$PWD", epoch))
    }

    private inner class SdListing : ListProvider {
        override suspend fun mounts(epoch: Long): List<GrblStorageReports.Mount> {
            session.legacyEntries(epoch)
            return listOf(GrblStorageReports.Mount("FatFs", "/"))
        }

        override fun supports(path: String) = true

        override suspend fun list(folder: GrblFolder, epoch: Long): List<FileSystemEntry> {
            val prefix = folder.path.trimEnd('/') + "/"
            val records = session.legacyEntries(epoch).filter { it.path.startsWith(prefix) }
            if (records.isEmpty() && folder.path != "/") {
                throw GrblStorageException(Kind.DIRECTORY_UNAVAILABLE, "Directory is no longer listed: ${folder.path}")
            }
            return children(folder, folder.path, records)
        }
    }

    private fun children(folder: GrblFolder, cwd: String, records: List<GrblStorageReports.Entry>): List<FileSystemEntry> {
        val prefix = cwd.trimEnd('/') + "/"
        val children = linkedMapOf<String, FileSystemEntry>()
        for ((path, size) in records) {
            if (size == null && path == "..") continue // Firmware's parent marker.
            if (path.startsWith('/') && !path.startsWith(prefix)) {
                throw GrblStorageException(Kind.MALFORMED_RESPONSE, "Storage entry outside $cwd: $path")
            }
            val parts = GrblStorageReports.segments(path.removePrefix(prefix))
            val name = parts.first()
            if (name !in children) {
                children[name] = if (parts.size > 1 || size == null) {
                    GrblFolder(prefix + name, name, folder, folder.mount, folder.hasMountedRoot)
                } else {
                    GrblFile(name, size, folder)
                }
            }
        }
        return children.values.toList()
    }

    private fun directoryCommand(path: String): String =
        "\$CWD=$path".takeIf { directoryPathSupported(path) }
            ?: throw GrblStorageException(Kind.INVALID_PATH, "Cannot send controller directory path: $path")

    private fun directoryPathSupported(path: String): Boolean =
        '\\' !in path && GrblProtocol.commandValidationError("\$CWD=$path") == null

    private interface FileReader {
        fun supports(mount: GrblStorageReports.Mount): Boolean
        fun supports(path: String): Boolean
        suspend fun read(mount: GrblStorageReports.Mount, path: String, epoch: Long): ByteArray
    }

    private inner class YModemReader : FileReader {
        override fun supports(mount: GrblStorageReports.Mount) = mount.isFatFs || mount.isLittleFs
        override fun supports(path: String) = ymodem.supportsReceivePath(path)

        override suspend fun read(mount: GrblStorageReports.Mount, path: String, epoch: Long): ByteArray {
            if (!supports(path)) {
                throw GrblStorageException(Kind.INVALID_PATH, "Cannot read controller path: $path")
            }
            verifyMount(mount, path, epoch)
            return ymodem.receive(path, epoch)
        }
    }

    private interface FileWriter {
        fun supports(mount: GrblStorageReports.Mount): Boolean
        fun supports(name: String, target: String): Boolean
        suspend fun write(folder: GrblFolder, name: String, content: ByteArray, replace: Boolean): File
    }

    private inner class YModemWriter(private val maxLength: Int) : FileWriter {
        override fun supports(mount: GrblStorageReports.Mount) = mount.isFatFs

        override fun supports(name: String, target: String): Boolean =
            name.isNotBlank() && name.first() != ' ' && name.last() !in ". " &&
                name.none { it in "/:*?\"<>|" } && target.all { it.code in 32..126 && it != '\\' } &&
                ':' !in target && target.length <= maxLength

        override suspend fun write(folder: GrblFolder, name: String, content: ByteArray, replace: Boolean): File {
            val path = folder.childPath(name)
            if (!supports(name, path)) {
                throw GrblStorageException(Kind.INVALID_PATH, "Cannot write controller path: $path")
            }
            if (!replace && lister is VfsListing && !GrblStorageReports.canReportFile(path, name)) {
                throw GrblStorageException(
                    Kind.INVALID_PATH,
                    "Cannot create $path because the controller may omit an existing file from its listing",
                )
            }

            val epoch = session.normalCommandEpoch
            if (lister is VfsListing) verifyMount(folder.mount, path, epoch)
            val listing = lister.list(folder, epoch)
            val existing = listing.firstOrNull { it.name.equals(name, ignoreCase = true) }
            if (!replace && existing != null) {
                throw GrblStorageException(Kind.FILE_EXISTS, "A controller entry already exists at $path")
            }
            if (replace && existing !is File) {
                throw GrblStorageException(Kind.FILE_NOT_FOUND, "No controller file to replace at $path")
            }

            ymodem.send(path, content, epoch)
            return GrblFile(name, content.size.toLong(), folder)
        }
    }

    private suspend fun verifyMount(expected: GrblStorageReports.Mount, target: String, epoch: Long) {
        // Retained handles can outlive a mount. The deepest mount owns an absolute path.
        val actual = GrblStorageReports.mounts(session.request("\$FI", epoch))
            .filter { target == it.path || target.startsWith(it.path.trimEnd('/') + "/") }
            .maxByOrNull { it.path.length }
        if (actual?.path != expected.path || !actual.name.equals(expected.name, ignoreCase = true)) {
            throw GrblStorageException(Kind.NOT_MOUNTED, "The ${expected.name} mount at ${expected.path} changed")
        }
    }

    private fun unsupportedTransfer(action: String): Nothing =
        throw GrblStorageException(Kind.UNSUPPORTED, "$action files is unavailable on this controller storage")

    private inner class GrblFolder(
        val path: String,
        override val name: String,
        override val folder: Folder?,
        val mount: GrblStorageReports.Mount,
        val hasMountedRoot: Boolean,
    ) : Folder {
        override val modifiedAt = null
        override val permissions = Permissions(
            read = lister.supports(path),
            write = fileWriter?.supports(mount) == true && lister.supports(path),
            delete = false,
        )

        override suspend fun list(): List<FileSystemEntry> = directoryAccess.withLock {
            lister.list(this, session.normalCommandEpoch)
        }

        fun childPath(name: String) = path.trimEnd('/') + "/" + name

        suspend fun writeFile(name: String, content: ByteArray, replace: Boolean): File = directoryAccess.withLock {
            val writer = fileWriter?.takeIf { it.supports(mount) } ?: unsupportedTransfer("Writing")
            writer.write(this, name, content, replace)
        }

        override suspend fun createFile(name: String, content: ByteArray): File =
            writeFile(name, content, replace = false)

        override suspend fun createFolder(name: String): Folder =
            throw NotImplementedError("Creating controller folders is not implemented")
    }

    private inner class GrblFile(
        override val name: String,
        override val size: Long,
        override val folder: GrblFolder,
    ) : File {
        private val path = folder.childPath(name)
        override val modifiedAt = null
        override val extension = if (name.lastIndexOf('.') > 0) FileExtension(name.substringAfterLast('.'))
        else FileExtension.NONE
        override val permissions = Permissions(
            read = fileReader?.supports(folder.mount) == true && fileReader.supports(path),
            write = folder.permissions.write && fileWriter?.supports(name, path) == true,
            delete = false,
        )

        override suspend fun load(): ByteArray = directoryAccess.withLock {
            val reader = fileReader?.takeIf { it.supports(folder.mount) } ?: unsupportedTransfer("Reading")
            reader.read(folder.mount, path, session.normalCommandEpoch)
        }

        override suspend fun save(content: ByteArray) {
            folder.writeFile(name, content, replace = true)
        }

        override suspend fun delete(): Unit = throw NotImplementedError("Deleting controller files is not implemented")
    }
}

private suspend fun MachineSession.legacyEntries(epoch: Long): List<GrblStorageReports.Entry> =
    GrblStorageReports.entries(request("\$F+", epoch)).onEach { (path, size) ->
        if (!path.startsWith('/') || size == null) {
            throw GrblStorageException(Kind.MALFORMED_RESPONSE, "Expected an absolute SD file path: $path")
        }
        GrblStorageReports.segments(path.removePrefix("/"))
    }

private suspend fun MachineSession.request(command: String, epoch: Long): List<String> {
    val reply = executeLine(command, epoch)
    reply.errorCode?.let { reject(command, it) }
    return reply.responseLines
}

internal fun reject(command: String, code: Int): Nothing {
    val kind = when (code) {
        3, 53 -> Kind.UNSUPPORTED
        60, 61, 62, 84 -> Kind.MEDIA_ERROR
        63 -> Kind.DIRECTORY_UNAVAILABLE
        64, 65 -> Kind.NOT_MOUNTED
        77, 78 -> Kind.ACCESS_DENIED
        else -> Kind.REJECTED
    }
    throw GrblStorageException(kind, "$command rejected with error:$code", errorCode = code)
}
