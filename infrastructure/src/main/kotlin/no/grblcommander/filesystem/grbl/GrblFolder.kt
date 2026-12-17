package no.grblcommander.filesystem.grbl

import no.grblcommander.filesystem.File
import no.grblcommander.filesystem.FileSystemEntry
import no.grblcommander.filesystem.Folder
import no.grblcommander.filesystem.grbl.GrblStorageException.Kind

internal class GrblFolder(
    val fileSystem: GrblFileSystem,
    val path: String,
    override val name: String,
    override val folder: Folder?,
    val mount: GrblStorageReports.Mount,
    val hasMountedRoot: Boolean,
) : Folder {
    override val modifiedAt = null
    override val permissions = fileSystem.folderPermissions(path, mount)

    override suspend fun list(): List<FileSystemEntry> = fileSystem.list(this)

    fun childPath(name: String) = path.trimEnd('/') + "/" + name

    fun children(cwd: String, records: List<GrblStorageReports.Entry>): List<FileSystemEntry> {
        val prefix = cwd.trimEnd('/') + "/"
        val children = linkedMapOf<String, FileSystemEntry>()
        for ((path, size) in records) {
            if (size == null && path == "..") continue // Firmware's parent marker.
            if (path.startsWith('/') && !path.startsWith(prefix)) {
                throw GrblStorageException(Kind.MALFORMED_RESPONSE, "Storage entry outside $cwd: $path")
            }
            val parts = GrblStorageReports.segments(path.removePrefix(prefix))
            val name = parts.first()
            if (name !in children) {
                children[name] = if (parts.size > 1 || size == null) {
                    GrblFolder(fileSystem, prefix + name, name, this, mount, hasMountedRoot)
                } else {
                    GrblFile(name, size, this)
                }
            }
        }
        return children.values.toList()
    }

    override suspend fun createFile(name: String, content: ByteArray): File =
        fileSystem.writeFile(this, name, content, replace = false)

    override suspend fun createFolder(name: String): Folder =
        throw NotImplementedError("Creating controller folders is not implemented")
}
