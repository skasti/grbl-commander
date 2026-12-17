package no.grblcommander.filesystem.grbl.ymodem

import no.grblcommander.filesystem.grbl.FileReader
import no.grblcommander.filesystem.grbl.GrblFile
import no.grblcommander.filesystem.grbl.GrblStorageException
import no.grblcommander.filesystem.grbl.GrblStorageException.Kind
import no.grblcommander.filesystem.grbl.GrblStorageReports
import no.grblcommander.filesystem.grbl.verifyMount
import no.grblcommander.machine.session.MachineSession

internal class YModemReader(private val session: MachineSession, private val ymodem: GrblYModem) : FileReader {
    override fun supports(file: GrblFile) = supportsMount(file.folder.mount) && ymodem.supportsReceivePath(file.path)

    private fun supportsMount(mount: GrblStorageReports.Mount) = mount.isFatFs || mount.isLittleFs

    override suspend fun read(file: GrblFile, epoch: Long): ByteArray {
        val mount = file.folder.mount
        val path = file.path
        if (!supportsMount(mount)) {
            throw GrblStorageException(Kind.UNSUPPORTED, "Reading files is unavailable on this controller storage")
        }
        if (!ymodem.supportsReceivePath(path)) {
            throw GrblStorageException(Kind.INVALID_PATH, "Cannot read controller path: $path")
        }
        session.verifyMount(mount, path, epoch)
        return ymodem.receive(path, epoch)
    }
}
