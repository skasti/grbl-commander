package no.grblcommander.filesystem.grbl

import no.grblcommander.filesystem.File
import no.grblcommander.filesystem.FileExtension

internal class GrblFile(
    override val name: String,
    override val size: Long,
    override val folder: GrblFolder,
) : File {
    private val fileSystem = folder.fileSystem
    private val path = folder.childPath(name)
    override val modifiedAt = null
    override val extension = if (name.lastIndexOf('.') > 0) FileExtension(name.substringAfterLast('.'))
    else FileExtension.NONE
    override val permissions = fileSystem.filePermissions(folder, name, path)

    override suspend fun load(): ByteArray = fileSystem.readFile(folder, path)

    override suspend fun save(content: ByteArray) {
        fileSystem.writeFile(folder, name, content, replace = true)
    }

    override suspend fun delete(): Unit = throw NotImplementedError("Deleting controller files is not implemented")
}
