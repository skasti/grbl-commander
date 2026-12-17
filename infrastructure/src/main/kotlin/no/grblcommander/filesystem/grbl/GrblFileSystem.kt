package no.grblcommander.filesystem.grbl

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import no.grblcommander.filesystem.File
import no.grblcommander.filesystem.FileSystemEntry
import no.grblcommander.filesystem.Folder
import no.grblcommander.filesystem.Permissions
import no.grblcommander.filesystem.grbl.GrblStorageException.Kind
import no.grblcommander.filesystem.grbl.ymodem.GrblYModem
import no.grblcommander.filesystem.grbl.ymodem.YModemReader
import no.grblcommander.filesystem.grbl.ymodem.YModemWriter
import no.grblcommander.machine.firmware.FirmwareInfo
import no.grblcommander.machine.firmware.FirmwarePlugin
import no.grblcommander.machine.firmware.OptionKey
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
        if (plugin.name == "FS stream") VfsListing(session) else SdListing(session)

    private fun getReader(plugin: FirmwarePlugin): FileReader? {
        if (plugin == FirmwarePlugin("SDCARD", "1.13")) return SdFileReader(session)
        if (!info.enabled(OptionKey.YModem) || plugin != FirmwarePlugin("FS stream", "1.17")) return null
        return YModemReader(session, ymodem)
    }

    private fun getWriter(plugin: FirmwarePlugin): FileWriter? {
        if (!info.enabled(OptionKey.YModem)) return null
        val maxLength = when (plugin) {
            FirmwarePlugin("FS stream", "1.17") -> VFS_YMODEM_PATH_LENGTH
            FirmwarePlugin("SDCARD", "1.13"), FirmwarePlugin("SDCARD", "1.14") -> LEGACY_YMODEM_PATH_LENGTH
            else -> return null
        }
        return YModemWriter(session, ymodem, lister, maxLength)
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
        paths.map { mount -> GrblFolder(this, mount.path, mount.path, parent, mount, hasMountedRoot) }
    }

    internal fun folderPermissions(path: String, mount: GrblStorageReports.Mount): Permissions {
        val canList = lister.supports(path)
        return Permissions(read = canList, write = canList && fileWriter?.supports(mount) == true, delete = false)
    }

    internal fun filePermissions(folder: GrblFolder, name: String, path: String) = Permissions(
        read = fileReader?.supports(folder.mount) == true && fileReader.supports(path),
        write = folder.permissions.write && fileWriter?.supports(name, path) == true,
        delete = false,
    )

    internal suspend fun list(folder: GrblFolder): List<FileSystemEntry> = directoryAccess.withLock {
        lister.list(folder, session.normalCommandEpoch)
    }

    internal suspend fun readFile(folder: GrblFolder, path: String): ByteArray = directoryAccess.withLock {
        val reader = fileReader?.takeIf { it.supports(folder.mount) } ?: unsupportedTransfer("Reading")
        reader.read(folder.mount, path, session.normalCommandEpoch)
    }

    internal suspend fun writeFile(folder: GrblFolder, name: String, content: ByteArray, replace: Boolean): File =
        directoryAccess.withLock {
            val writer = fileWriter?.takeIf { it.supports(folder.mount) } ?: unsupportedTransfer("Writing")
            writer.write(folder, name, content, replace)
        }

    private fun unsupportedTransfer(action: String): Nothing =
        throw GrblStorageException(Kind.UNSUPPORTED, "$action files is unavailable on this controller storage")
}
