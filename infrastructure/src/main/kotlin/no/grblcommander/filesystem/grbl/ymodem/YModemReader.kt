package no.grblcommander.filesystem.grbl.ymodem

import no.grblcommander.filesystem.grbl.FileReader
import no.grblcommander.filesystem.grbl.GrblFile
import no.grblcommander.filesystem.grbl.VfsListing

internal class YModemReader(private val ymodem: GrblYModem, private val lister: VfsListing) : FileReader {
    override fun supports(file: GrblFile) = supportsPath(file.path) && ymodem.supportsReceivePath(file.path)

    private fun supportsPath(path: String) = lister.mountFor(path)?.let { it.isFatFs || it.isLittleFs } == true

    override suspend fun read(file: GrblFile, epoch: Long) = ymodem.receive(file.path, epoch)
}
