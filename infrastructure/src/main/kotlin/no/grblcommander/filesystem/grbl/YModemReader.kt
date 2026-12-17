package no.grblcommander.filesystem.grbl

import no.grblcommander.filesystem.grbl.GrblStorageException.Kind
import no.grblcommander.machine.session.MachineSession

internal class YModemReader(private val session: MachineSession, private val ymodem: GrblYModem) : FileReader {
    override fun supports(mount: GrblStorageReports.Mount) = mount.isFatFs || mount.isLittleFs
    override fun supports(path: String) = ymodem.supportsReceivePath(path)

    override suspend fun read(mount: GrblStorageReports.Mount, path: String, epoch: Long): ByteArray {
        if (!supports(path)) {
            throw GrblStorageException(Kind.INVALID_PATH, "Cannot read controller path: $path")
        }
        session.verifyMount(mount, path, epoch)
        return ymodem.receive(path, epoch)
    }
}
