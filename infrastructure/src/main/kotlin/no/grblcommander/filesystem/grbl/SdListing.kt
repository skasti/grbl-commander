package no.grblcommander.filesystem.grbl

import no.grblcommander.filesystem.FileSystemEntry
import no.grblcommander.filesystem.grbl.GrblStorageException.Kind
import no.grblcommander.machine.session.MachineSession

internal class SdListing(private val session: MachineSession) : ListProvider {
    override suspend fun roots(epoch: Long): List<String> {
        session.legacyEntries(epoch)
        return listOf("/")
    }

    override fun supports(path: String) = true

    override suspend fun list(folder: GrblFolder, epoch: Long): List<FileSystemEntry> {
        val prefix = folder.path.trimEnd('/') + "/"
        val records = session.legacyEntries(epoch).filter { it.path.startsWith(prefix) }
        if (records.isEmpty() && folder.path != "/") {
            throw GrblStorageException(Kind.DIRECTORY_UNAVAILABLE, "Directory is no longer listed: ${folder.path}")
        }
        return folder.children(folder.path, records)
    }
}

internal suspend fun MachineSession.legacyEntries(epoch: Long): List<GrblStorageReports.Entry> =
    GrblStorageReports.entries(request("\$F+", epoch)).onEach { (path, size) ->
        if (!path.startsWith('/') || size == null) {
            throw GrblStorageException(Kind.MALFORMED_RESPONSE, "Expected an absolute SD file path: $path")
        }
        GrblStorageReports.segments(path.removePrefix("/"))
    }
