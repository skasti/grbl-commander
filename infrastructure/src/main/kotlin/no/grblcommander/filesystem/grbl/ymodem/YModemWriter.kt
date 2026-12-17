package no.grblcommander.filesystem.grbl.ymodem

import no.grblcommander.filesystem.File
import no.grblcommander.filesystem.grbl.FileWriter
import no.grblcommander.filesystem.grbl.GrblFile
import no.grblcommander.filesystem.grbl.GrblFolder
import no.grblcommander.filesystem.grbl.GrblStorageException
import no.grblcommander.filesystem.grbl.GrblStorageException.Kind
import no.grblcommander.filesystem.grbl.GrblStorageReports
import no.grblcommander.filesystem.grbl.ListProvider
import no.grblcommander.filesystem.grbl.VfsListing
import no.grblcommander.machine.session.MachineSession

internal class YModemWriter(
    private val session: MachineSession,
    private val ymodem: GrblYModem,
    private val lister: ListProvider,
    private val maxLength: Int,
) : FileWriter {
    override fun supportsPath(path: String) = lister !is VfsListing || lister.mountFor(path)?.isFatFs == true

    override fun supports(name: String, target: String): Boolean =
        supportsPath(target) && validNameAndPath(name, target)

    private fun validNameAndPath(name: String, target: String) =
        name.isNotBlank() && name.first() != ' ' && name.last() !in ". " &&
            name.none { it in "/:*?\"<>|" } && target.all { it.code in 32..126 && it != '\\' } &&
            ':' !in target && target.length <= maxLength

    override suspend fun write(folder: GrblFolder, name: String, content: ByteArray, replace: Boolean): File {
        val path = folder.childPath(name)
        if (!supportsPath(path)) {
            throw GrblStorageException(Kind.UNSUPPORTED, "Writing files is unavailable on this controller storage")
        }
        if (!validNameAndPath(name, path)) {
            throw GrblStorageException(Kind.INVALID_PATH, "Cannot write controller path: $path")
        }
        if (!replace && lister is VfsListing && !GrblStorageReports.canReportFile(path, name)) {
            throw GrblStorageException(
                Kind.INVALID_PATH,
                "Cannot create $path because the controller may omit an existing file from its listing",
            )
        }

        val epoch = session.normalCommandEpoch
        if (lister is VfsListing) lister.verifyMount(path, epoch)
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
