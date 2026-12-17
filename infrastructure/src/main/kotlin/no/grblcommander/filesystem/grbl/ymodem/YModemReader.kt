package no.grblcommander.filesystem.grbl.ymodem

import no.grblcommander.filesystem.grbl.FileReader
import no.grblcommander.filesystem.grbl.GrblFile
import no.grblcommander.filesystem.grbl.GrblStorageException
import no.grblcommander.filesystem.grbl.GrblStorageException.Kind
import no.grblcommander.filesystem.grbl.VfsListing

internal class YModemReader(private val ymodem: GrblYModem, private val lister: VfsListing) : FileReader {
    override fun supports(file: GrblFile) = supportsPath(file.path) && ymodem.supportsReceivePath(file.path)

    private fun supportsPath(path: String) = lister.mountFor(path)?.let { it.isFatFs || it.isLittleFs } == true

    override suspend fun read(file: GrblFile, epoch: Long): ByteArray {
        val path = file.path
        if (!supportsPath(path)) {
            throw GrblStorageException(Kind.UNSUPPORTED, "Reading files is unavailable on this controller storage")
        }
        if (!ymodem.supportsReceivePath(path)) {
            throw GrblStorageException(Kind.INVALID_PATH, "Cannot read controller path: $path")
        }
        lister.verifyMount(path, epoch)
        return ymodem.receive(path, epoch)
    }
}
