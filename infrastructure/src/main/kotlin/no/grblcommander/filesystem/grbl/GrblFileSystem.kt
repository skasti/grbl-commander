package no.grblcommander.filesystem.grbl

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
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

/**
 * Called under the application's ordinary command reservation. Each later list request must use
 * the same session under a fresh reservation, which supplies that operation's command epoch.
 */
suspend fun discoverGrblRoots(
    session: MachineSession,
    epoch: Long,
    listInSession: suspend (suspend (Long) -> List<FileSystemEntry>) -> List<FileSystemEntry>,
): List<Folder> {
    val protocol = storageProtocol(session.firmwareInfo)
    val paths = when (protocol) {
        StorageProtocol.VFS -> GrblStorageReports.mounts(session.request("\$FI", epoch))
        StorageProtocol.LEGACY_SD -> {
            session.legacyEntries(epoch) // Verify the command even when the card reports no files.
            listOf("/")
        }
    }
    return GrblFileSystem(session, protocol, "/" in paths, listInSession).roots(paths)
}

private enum class StorageProtocol { VFS, LEGACY_SD }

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

private class GrblFileSystem(
    private val session: MachineSession,
    private val protocol: StorageProtocol,
    private val hasMountedRoot: Boolean,
    private val listInSession: suspend (suspend (Long) -> List<FileSystemEntry>) -> List<FileSystemEntry>,
) {
    fun roots(paths: List<String>): List<Folder> = paths.map { GrblFolder(it, it, null) }

    private suspend fun readEntries(epoch: Long) = GrblStorageReports.entries(session.request("\$F+", epoch))

    private suspend fun listCurrent(folder: GrblFolder, epoch: Long): List<FileSystemEntry> {
        val target = folder.path
        val original = workingDirectory(epoch)
        if (target == original) return children(folder, original, readEntries(epoch))

        val change = directoryCommand(target)
        val restore = directoryCommand(original)
        // On current VFS builds "/" can be a hidden placeholder which rejects $CWD.
        // Confirm that it can be restored before leaving it when no mount at "/" was reported.
        if (original == "/" && !hasMountedRoot) session.request(restore, epoch)
        currentCoroutineContext().ensureActive()

        var restoreRequired = false
        var failure: Throwable? = null
        try {
            // Settle each admitted exchange without abandoning its acknowledgment. Cancellation
            // can then restore CWD with the same reservation and epoch before they are released.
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
        if (records.isEmpty() && folder.folder != null) {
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
                children[name] = if (parts.size > 1 || size == null) GrblFolder(prefix + name, name, folder)
                else GrblFile(name, size, folder)
            }
        }
        return children.values.toList()
    }

    private fun directoryCommand(path: String): String =
        "\$CWD=$path".takeIf { directoryPathSupported(path) }
            ?: throw GrblStorageException(Kind.INVALID_PATH, "Cannot send controller directory path: $path")

    private fun directoryPathSupported(path: String): Boolean =
        '\\' !in path && GrblProtocol.commandValidationError("\$CWD=$path") == null

    private inner class GrblFolder(val path: String, override val name: String, override val folder: Folder?) : Folder {
        override val modifiedAt = null
        override val permissions = Permissions(
            read = protocol == StorageProtocol.LEGACY_SD || directoryPathSupported(path), write = false, delete = false,
        )

        override suspend fun list(): List<FileSystemEntry> = listInSession { epoch ->
            when (protocol) {
                StorageProtocol.VFS -> listCurrent(this, epoch)
                StorageProtocol.LEGACY_SD -> listLegacy(this, epoch)
            }
        }

        override suspend fun createFile(name: String, content: ByteArray): File =
            throw NotImplementedError("Creating controller files is not implemented")

        override suspend fun createFolder(name: String): Folder =
            throw NotImplementedError("Creating controller folders is not implemented")
    }

    private class GrblFile(override val name: String, override val size: Long, override val folder: Folder) : File {
        override val modifiedAt = null
        override val extension = if (name.lastIndexOf('.') > 0) FileExtension(name.substringAfterLast('.'))
        else FileExtension.NONE
        override val permissions = Permissions(read = false, write = false, delete = false)

        override suspend fun load(): ByteArray = throw NotImplementedError("Loading controller files is not implemented")
        override suspend fun save(content: ByteArray): Unit =
            throw NotImplementedError("Saving controller files is not implemented")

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

private fun reject(command: String, code: Int): Nothing {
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
