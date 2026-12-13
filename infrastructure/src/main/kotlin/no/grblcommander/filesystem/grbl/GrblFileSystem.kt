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
import java.io.IOException

private enum class StorageProtocol { VFS, LEGACY_SD }

private const val LEGACY_YMODEM_PATH_LENGTH = 31 // Space for a NUL in the firmware's 32-byte field.
private const val VFS_YMODEM_PATH_LENGTH = 1012 // A 1 KiB block zero also holds the length and two NULs.

private fun storageProtocol(info: FirmwareInfo): StorageProtocol {
    val plugins = info.plugins.orEmpty()
    if (FirmwarePlugin("FS stream", "1.17") in plugins) return StorageProtocol.VFS
    if (FirmwarePlugin("SDCARD", "1.14") in plugins) return StorageProtocol.LEGACY_SD

    val options = listOf(OptionKey.SDCard, OptionKey.FileSystem, OptionKey.YModem)
        .filter(info::enabled).mapNotNull(OptionKey::code)
    val observed = options.joinToString().ifEmpty { "none" }
    throw GrblStorageException(
        Kind.UNSUPPORTED,
        "No supported grblHAL storage plugin version observed (storage options: $observed). " +
            "Use extended firmware information to identify the plugin.",
    )
}

/** Filesystem handles and directory navigation for a single machine session. */
class GrblFileSystem(private val session: MachineSession) {
    private val directoryAccess = Mutex()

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
        val protocol = storageProtocol(session.firmwareInfo)
        val paths = when (protocol) {
            StorageProtocol.VFS -> GrblStorageReports.mounts(session.request("\$FI", epoch))
            StorageProtocol.LEGACY_SD -> {
                session.legacyEntries(epoch) // Verify the command even when the card reports no files.
                listOf(GrblStorageReports.Mount("FatFs", "/"))
            }
        }
        val hasMountedRoot = paths.any { it.path == "/" }
        paths.map { GrblFolder(it.path, it.path, parent, protocol, hasMountedRoot, it) }
    }

    private suspend fun readEntries(epoch: Long) = GrblStorageReports.entries(session.request("\$F+", epoch))

    private suspend fun listCurrent(folder: GrblFolder, epoch: Long): List<FileSystemEntry> {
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

    private suspend fun listLegacy(folder: GrblFolder, epoch: Long): List<FileSystemEntry> {
        val prefix = folder.path.trimEnd('/') + "/"
        val records = session.legacyEntries(epoch).filter { it.path.startsWith(prefix) }
        if (records.isEmpty() && folder.path != "/") {
            throw GrblStorageException(Kind.DIRECTORY_UNAVAILABLE, "Directory is no longer listed: ${folder.path}")
        }
        return children(folder, folder.path, records)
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
                    GrblFolder(prefix + name, name, folder, folder.protocol, folder.hasMountedRoot, folder.mount)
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

    private suspend fun writeFile(folder: GrblFolder, name: String, content: ByteArray, replace: Boolean): File =
        directoryAccess.withLock {
            if (!folder.supportsWrite()) unsupportedTransfer("Writing")
            val path = folder.childPath(name)
            if (!folder.writePathSupported(name)) {
                throw GrblStorageException(Kind.INVALID_PATH, "Cannot write controller path: $path")
            }

            val epoch = session.normalCommandEpoch
            val listing = when (folder.protocol) {
                StorageProtocol.VFS -> {
                    verifyMount(folder.mount, path, epoch)
                    listCurrent(folder, epoch)
                }
                StorageProtocol.LEGACY_SD -> listLegacy(folder, epoch)
            }
            val existing = listing.firstOrNull { it.name.equals(name, ignoreCase = true) }
            if (!replace && existing != null) {
                throw GrblStorageException(Kind.FILE_EXISTS, "A controller entry already exists at $path")
            }
            if (replace && existing !is File) {
                throw GrblStorageException(Kind.FILE_NOT_FOUND, "No controller file to replace at $path")
            }

            transfer(epoch, path, writing = true) { send(path, content) }
            GrblFile(name, content.size.toLong(), folder)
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

    private suspend fun <T> transfer(
        epoch: Long,
        path: String,
        writing: Boolean,
        exchange: suspend GrblYModem.() -> T,
    ): T {
        // A previous lease invalidates the cached report. Query through the
        // ordinary session before borrowing the stream. Admission remains there.
        session.queryStatus()
        var protocol: GrblYModem? = null
        val lease = session.acquireTransportLease(cleanup = { lease ->
            if (protocol?.needsRecovery == true) GrblYModem.recover(lease)
        })
        val result = try {
            // Grant advances the epoch once. A reset before grant invalidates
            // any metadata checked while preparing this exchange.
            if (session.normalCommandEpoch != epoch + 1) {
                throw CommandCorrelationException("The controller file transfer belongs to an expired command epoch")
            }
            val ymodem = GrblYModem(lease)
            protocol = ymodem
            ymodem.exchange()
        } catch (error: IOException) {
            if (error is GrblStorageException) throw error
            val kind = if (writing) Kind.WRITE_UNCONFIRMED else Kind.TRANSFER_FAILED
            val message = if (writing) "Could not confirm controller write to" else "Could not read controller file"
            throw GrblStorageException(kind, "$message $path. ${error.message}", cause = error)
        } finally {
            lease.close()
            withContext(NonCancellable) { lease.awaitReleased() }
        }
        currentCoroutineContext().ensureActive()
        return result
    }

    private fun unsupportedTransfer(action: String): Nothing =
        throw GrblStorageException(Kind.UNSUPPORTED, "$action files is unavailable on this controller storage")

    private inner class GrblFolder(
        val path: String,
        override val name: String,
        override val folder: Folder?,
        val protocol: StorageProtocol,
        val hasMountedRoot: Boolean,
        val mount: GrblStorageReports.Mount,
    ) : Folder {
        override val modifiedAt = null
        override val permissions = Permissions(
            read = protocol == StorageProtocol.LEGACY_SD || directoryPathSupported(path),
            write = supportsWrite() && (protocol == StorageProtocol.LEGACY_SD || directoryPathSupported(path)),
            delete = false,
        )

        override suspend fun list(): List<FileSystemEntry> = directoryAccess.withLock {
            val epoch = session.normalCommandEpoch
            when (protocol) {
                StorageProtocol.VFS -> listCurrent(this, epoch)
                StorageProtocol.LEGACY_SD -> listLegacy(this, epoch)
            }
        }

        fun childPath(name: String) = path.trimEnd('/') + "/" + name

        fun supportsRead() =
            protocol == StorageProtocol.VFS && (mount.isFatFs || mount.isLittleFs) &&
                session.firmwareInfo.enabled(OptionKey.YModem)

        fun supportsWrite() = mount.isFatFs && session.firmwareInfo.enabled(OptionKey.YModem)

        fun writePathSupported(name: String): Boolean {
            val target = childPath(name)
            val maxLength = when (protocol) {
                StorageProtocol.LEGACY_SD -> LEGACY_YMODEM_PATH_LENGTH
                StorageProtocol.VFS -> VFS_YMODEM_PATH_LENGTH
            }
            return name.isNotBlank() && name.first() != ' ' && name.last() !in ". " &&
                name.none { it in "/:*?\"<>|" } && target.all { it.code in 32..126 && it != '\\' } &&
                ':' !in target && target.length <= maxLength
        }

        override suspend fun createFile(name: String, content: ByteArray): File =
            writeFile(this, name, content, replace = false)

        override suspend fun createFolder(name: String): Folder =
            throw NotImplementedError("Creating controller folders is not implemented")
    }

    private inner class GrblFile(
        override val name: String,
        override val size: Long,
        override val folder: GrblFolder,
    ) : File {
        private val path = folder.childPath(name)
        private val uploadCommand = "\$YUP=$path"
        override val modifiedAt = null
        override val extension = if (name.lastIndexOf('.') > 0) FileExtension(name.substringAfterLast('.'))
        else FileExtension.NONE
        override val permissions = Permissions(
            read = folder.supportsRead() && readPathSupported(),
            write = folder.permissions.write && folder.writePathSupported(name),
            delete = false,
        )

        private fun readPathSupported() = '\\' !in path && GrblProtocol.commandValidationError(uploadCommand) == null

        override suspend fun load(): ByteArray = directoryAccess.withLock {
            if (!folder.supportsRead()) unsupportedTransfer("Reading")
            if (!readPathSupported()) {
                throw GrblStorageException(Kind.INVALID_PATH, "Cannot read controller path: $path")
            }
            val epoch = session.normalCommandEpoch
            verifyMount(folder.mount, path, epoch)
            transfer(epoch, path, writing = false) { receive(uploadCommand, path) }
        }

        override suspend fun save(content: ByteArray) {
            writeFile(folder, name, content, replace = true)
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
