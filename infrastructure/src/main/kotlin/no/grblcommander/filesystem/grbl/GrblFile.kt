package no.grblcommander.filesystem.grbl

import no.grblcommander.filesystem.File
import no.grblcommander.filesystem.FileExtension
import no.grblcommander.filesystem.grbl.GrblStorageException.Kind

internal class GrblFile(
    override val name: String,
    override val size: Long,
    override val folder: GrblFolder,
) : File {
    private val fileSystem = folder.fileSystem
    val path = folder.childPath(name)
    override val modifiedAt = null
    override val extension = if (name.lastIndexOf('.') > 0) FileExtension(name.substringAfterLast('.'))
    else FileExtension.NONE
    val reader = fileSystem.readerFor(this)
    override val permissions = fileSystem.filePermissions(this)

    override suspend fun load(): ByteArray {
        if (!permissions.read) throw GrblStorageException(Kind.UNSUPPORTED, "Cannot read controller file: $path")
        return fileSystem.readFile(this)
    }

    override suspend fun save(content: ByteArray) {
        if (!permissions.write) throw GrblStorageException(Kind.UNSUPPORTED, "Cannot write controller file: $path")
        fileSystem.writeFile(folder, name, content, replace = true)
    }

    override suspend fun delete(): Unit = throw NotImplementedError("Deleting controller files is not implemented")
}
