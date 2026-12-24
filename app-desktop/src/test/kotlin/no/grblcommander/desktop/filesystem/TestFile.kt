package no.grblcommander.desktop.filesystem

import no.grblcommander.filesystem.*
import java.io.IOException
import kotlin.time.Instant

internal class TestFile(
    override val name: String,
    override val folder: Folder,
    var contents: String = "",
    readable: Boolean = true,
    writable: Boolean = false,
    private val readError: IOException? = null,
) : File {
    override val permissions = Permissions(readable, writable, false)
    override val modifiedAt: Instant? = null
    override val extension = FileExtension(name.substringAfterLast('.'))
    override val size = contents.encodeToByteArray().size.toLong()
    var reads = 0
        private set

    override suspend fun load(): ByteArray {
        reads++
        readError?.let { throw it }
        return contents.encodeToByteArray()
    }

    var saveError: IOException? = null

    override suspend fun save(content: ByteArray) {
        check(permissions.write && folder.permissions.write)
        saveError?.let { throw it }
        contents = content.decodeToString()
    }

    override suspend fun delete(): Unit = error("Read only")
}
