package no.grblcommander.filesystem

import kotlin.time.Instant

sealed interface FileSystemEntry {
    /** The immediate parent, or null for a configured root. */
    val folder: Folder?
    val name: String
    val permissions: Permissions
    val modifiedAt: Instant?
}

interface Folder : FileSystemEntry {
    suspend fun list(): List<FileSystemEntry>

    /** Create a new file. An existing file must never be silently overwritten. */
    suspend fun createFile(name: String, content: ByteArray = byteArrayOf()): File

    /** Create an immediate subfolder. Fails if an entry already exists with that name. */
    suspend fun createFolder(name: String): Folder
}

interface File : FileSystemEntry {
    override val folder: Folder
    val extension: FileExtension
    val size: Long

    suspend fun load(): ByteArray

    /** Replace the contents of an existing file. */
    suspend fun save(content: ByteArray)
    suspend fun delete()
}

/** Advisory permissions for listing/loading, creating/saving, and deleting a file. */
data class Permissions(val read: Boolean, val write: Boolean, val delete: Boolean)

@JvmInline
value class FileExtension private constructor(val value: String) {
    companion object {
        operator fun invoke(value: String): FileExtension = FileExtension(value.lowercase())

        val NC = FileExtension("nc")
        val NONE = FileExtension("")
    }
}
