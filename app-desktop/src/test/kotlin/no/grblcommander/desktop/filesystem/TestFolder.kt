package no.grblcommander.desktop.filesystem

import no.grblcommander.filesystem.*
import kotlin.time.Instant

internal class TestFolder(
    override val name: String,
    override val folder: Folder? = null,
    readable: Boolean = true,
    writable: Boolean = false,
) : Folder {
    override val permissions = Permissions(readable, writable, false)
    override val modifiedAt: Instant? = null
    var entries: List<FileSystemEntry> = emptyList()
    var beforeList: suspend () -> Unit = {}
    var listings = 0
        private set

    override suspend fun list(): List<FileSystemEntry> {
        listings++
        beforeList()
        return entries
    }

    override suspend fun createFile(name: String, content: ByteArray): File = error("Read only")
    override suspend fun createFolder(name: String): Folder = error("Read only")
}
