package no.grblcommander.filesystem.nativefs

import java.io.IOException
import java.nio.file.AccessDeniedException
import java.nio.file.DirectoryIteratorException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.NotDirectoryException
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.TRUNCATE_EXISTING
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.BasicFileAttributes
import kotlin.time.Instant
import kotlin.time.toKotlinInstant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import no.grblcommander.filesystem.File
import no.grblcommander.filesystem.FileExtension
import no.grblcommander.filesystem.FileSystemEntry
import no.grblcommander.filesystem.Folder
import no.grblcommander.filesystem.Permissions

/** Checks the host path syntax without accessing the configured directory. */
fun validateNativeRootDirectory(directory: String) {
    nativeRootPath(directory)
}

/** Binds an absolute host directory. An unavailable directory can become usable on a later access. */
suspend fun nativeRoot(directory: String): Folder = withContext(Dispatchers.IO) {
    NativeFileSystem(nativeRootPath(directory).normalize()).root()
}

/** A named root whose directory is first accessed by a filesystem operation. */
fun nativeRootHandle(directory: String, name: String): Folder =
    NativeFileSystem(nativeRootPath(directory).normalize()).unresolvedRoot(name)

private fun nativeRootPath(directory: String): Path {
    val path = Path.of(directory)
    require(path.isAbsolute && path.none { it.toString() == ".." }) {
        "A native root requires an absolute directory without parent traversal"
    }
    return path
}

private class NativeFileSystem(private val configured: Path) {
    private data class Boundary(val path: Path, val key: Any?)

    private val posixPermissions = "posix" in configured.fileSystem.supportedFileAttributeViews()

    // A failed lookup can be retried. After binding, an old handle must never follow a retargeted root.
    private val boundary by lazy {
        val path = configured.toRealPath()
        val attributes = attributes(path)
        if (!attributes.isDirectory) throw NotDirectoryException(path.toString())
        Boundary(path, attributes.fileKey())
    }

    fun unresolvedRoot(name: String): Folder =
        NativeFolder(name, null, Metadata(Permissions(read = true, write = false, delete = false), modifiedAt = null))

    fun root(): Folder {
        val metadata = try {
            val path = checkedRoot()
            metadata(path, attributes(path), directory = true)
        } catch (_: IOException) {
            Metadata(Permissions(read = false, write = false, delete = false), modifiedAt = null)
        }
        return NativeFolder(configured.fileName?.toString() ?: configured.toString(), null, metadata)
    }

    private fun checkedRoot(): Path {
        val (path, key) = boundary
        if (configured.toRealPath().toString() != path.toString()) throw outsideRoot(configured)
        val attributes = attributes(path)
        if (!attributes.isDirectory) throw NotDirectoryException(path.toString())
        if (key != null && attributes.fileKey() != key) {
            throw NoSuchFileException(configured.toString(), null, "Configured root has changed")
        }
        return path
    }

    private fun checkedFolder(folder: NativeFolder): Path {
        val parent = folder.folder ?: return checkedRoot()
        val path = checkedFolder(parent).resolve(folder.name)
        val attributes = confinedAttributes(path) ?: throw outsideRoot(path)
        if (!attributes.isDirectory) throw NotDirectoryException(path.toString())
        return path
    }

    private fun checkedFile(file: NativeFile): Path {
        val path = checkedFolder(file.folder).resolve(file.name)
        val attributes = confinedAttributes(path) ?: throw outsideRoot(path)
        if (!attributes.isRegularFile) throw AccessDeniedException(path.toString(), null, "Expected a regular file")
        return path
    }

    private fun attributes(path: Path): BasicFileAttributes =
        Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)

    private fun confinedAttributes(path: Path): BasicFileAttributes? {
        val attributes = attributes(path)
        // toRealPath also resolves Windows junctions, which can appear as directories in basic attributes.
        return attributes.takeIf { !it.isSymbolicLink && path.toRealPath().toString() == path.toString() }
    }

    private fun outsideRoot(path: Path) =
        AccessDeniedException(path.toString(), null, "Path changed or redirects through a link")

    private data class Metadata(val permissions: Permissions, val modifiedAt: Instant?)

    private fun metadata(path: Path, attributes: BasicFileAttributes, directory: Boolean): Metadata {
        val search = !directory || !posixPermissions || Files.isExecutable(path)
        val parent = path.parent
        val delete = when {
            directory -> false
            posixPermissions -> Files.isWritable(parent) && Files.isExecutable(parent)
            else -> Files.isWritable(parent) && Files.isWritable(path)
        }
        return Metadata(
            Permissions(Files.isReadable(path) && search, Files.isWritable(path) && search, delete),
            attributes.lastModifiedTime().toInstant().toKotlinInstant(),
        )
    }

    private fun regularFile(path: Path, folder: NativeFolder, attributes: BasicFileAttributes) =
        NativeFile(path.fileName.toString(), folder, metadata(path, attributes, directory = false), attributes.size())

    private fun directory(path: Path, folder: NativeFolder, attributes: BasicFileAttributes) =
        NativeFolder(path.fileName.toString(), folder, metadata(path, attributes, directory = true))

    private inner class NativeFolder(
        override val name: String,
        override val folder: NativeFolder?,
        metadata: Metadata,
    ) : Folder {
        @Volatile
        override var permissions = metadata.permissions
            private set
        override val modifiedAt = metadata.modifiedAt

        override suspend fun list(): List<FileSystemEntry> = withContext(Dispatchers.IO) {
            val path = checkedFolder(this@NativeFolder)
            // A named root has no observed write permission until it is browsed.
            if (folder == null) permissions = metadata(path, attributes(path), directory = true).permissions
            Files.newDirectoryStream(path).use { children ->
                try {
                    children.mapNotNull { child ->
                        ensureActive()
                        val attributes = try {
                            confinedAttributes(child)
                        } catch (_: NoSuchFileException) {
                            // A child may disappear after the directory stream yields its name.
                            null
                        }
                        when {
                            attributes == null -> null
                            attributes.isDirectory -> directory(child, this@NativeFolder, attributes)
                            attributes.isRegularFile -> regularFile(child, this@NativeFolder, attributes)
                            else -> null
                        }
                    }
                } catch (failure: DirectoryIteratorException) {
                    throw failure.cause ?: failure
                }
            }
        }

        override suspend fun createFile(name: String, content: ByteArray): File = withContext(Dispatchers.IO) {
            val path = childPath(name)
            Files.write(path, content, WRITE, CREATE_NEW, NOFOLLOW_LINKS)
            regularFile(path, this@NativeFolder, attributes(path))
        }

        override suspend fun createFolder(name: String): Folder = withContext(Dispatchers.IO) {
            val path = Files.createDirectory(childPath(name))
            directory(path, this@NativeFolder, attributes(path))
        }

        private fun childPath(name: String): Path {
            val child = configured.fileSystem.getPath(name)
            require(child.root == null && child.fileName?.toString() == name && name.isNotEmpty() && name != "." && name != "..") {
                "Creating a child requires a single entry name"
            }
            return checkedFolder(this).resolve(child)
        }
    }

    private inner class NativeFile(
        override val name: String,
        override val folder: NativeFolder,
        metadata: Metadata,
        override val size: Long,
    ) : File {
        override val permissions = metadata.permissions
        override val modifiedAt = metadata.modifiedAt
        override val extension = name.lastIndexOf('.').let { dot ->
            if (dot <= 0) FileExtension.NONE else FileExtension(name.substring(dot + 1))
        }

        override suspend fun load(): ByteArray = withContext(Dispatchers.IO) {
            Files.newInputStream(checkedFile(this@NativeFile), NOFOLLOW_LINKS).use { it.readBytes() }
        }

        override suspend fun save(content: ByteArray): Unit = withContext(Dispatchers.IO) {
            Files.write(checkedFile(this@NativeFile), content, WRITE, TRUNCATE_EXISTING, NOFOLLOW_LINKS)
        }

        override suspend fun delete() = withContext(Dispatchers.IO) {
            Files.delete(checkedFile(this@NativeFile))
        }
    }
}
