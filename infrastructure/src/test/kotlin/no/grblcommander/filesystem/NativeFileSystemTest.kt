package no.grblcommander.filesystem

import java.nio.file.AccessDeniedException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.NotDirectoryException
import java.nio.file.Path
import java.nio.file.attribute.DosFileAttributeView
import java.nio.file.attribute.FileTime
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import no.grblcommander.filesystem.nativefs.nativeRoot
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Instant

class NativeFileSystemTest : FileSystemContractTest() {
    @TempDir lateinit var workspace: Path

    override suspend fun rootWithProgram(content: ByteArray): Folder {
        val path = Files.createDirectory(workspace.resolve("root"))
        val jobs = Files.createDirectory(path.resolve("jobs"))
        Files.write(jobs.resolve("P200.NC"), content)
        return nativeRoot(path.toString())
    }

    @Test
    fun `create empty files and replace contents without recreating missing files`(): Unit = runBlocking {
        val root = nativeRoot(workspace.toString())
        assertEquals(Permissions(read = true, write = true, delete = false), root.permissions)
        assertTrue(root.list().isEmpty())

        val file = root.createFile("README")
        assertSame(root, file.folder)
        assertEquals(FileExtension.NONE, file.extension)
        assertEquals(0L, file.size)
        assertEquals(Permissions(read = true, write = true, delete = true), file.permissions)
        assertContentEquals(byteArrayOf(), file.load())

        file.save(byteArrayOf(-1, 12))
        assertFailsWith<FileAlreadyExistsException> { root.createFile("README", byteArrayOf(5)) }
        assertContentEquals(byteArrayOf(-1, 12), file.load())
        file.save(byteArrayOf(7))
        assertContentEquals(byteArrayOf(7), file.load())

        file.delete()
        assertFailsWith<NoSuchFileException> { file.load() }
        assertFailsWith<NoSuchFileException> { file.save(byteArrayOf(0)) }
        assertFailsWith<NoSuchFileException> { file.delete() }
        assertTrue(root.list().isEmpty())
    }

    @Test
    fun `create a subfolder and use its returned handle`(): Unit = runBlocking {
        val root = nativeRoot(workspace.toString())
        val jobs = root.createFolder("jobs")

        assertSame(root, jobs.folder)
        assertEquals("jobs", jobs.name)
        assertTrue(jobs.list().isEmpty())
        val file = jobs.createFolder("nested").createFile("part.nc", byteArrayOf(3))

        val listed = assertIs<Folder>(root.list().single())
        assertEquals(jobs.name, listed.name)
        assertEquals("nested", listed.list().single().name)
        assertFailsWith<FileAlreadyExistsException> { root.createFolder("jobs") }
        assertFailsWith<FileAlreadyExistsException> { file.folder.createFolder(file.name) }
        assertContentEquals(byteArrayOf(3), file.load())
    }

    @Test
    fun `create and list preserve names byte size and modification time`(): Unit = runBlocking {
        val root = nativeRoot(workspace.toString())
        val file = root.createFile("Æ Ø.PaRt", byteArrayOf(0, -1))
        val path = workspace.resolve(file.name)
        val modified = Instant.parse("2026-01-02T03:04:06Z")
        Files.setLastModifiedTime(path, FileTime.fromMillis(modified.toEpochMilliseconds()))

        val listed = assertIs<File>(root.list().single())
        assertEquals("Æ Ø.PaRt", listed.name)
        assertEquals(FileExtension("part"), listed.extension)
        assertEquals(2L, listed.size)
        assertEquals(modified, listed.modifiedAt)
        assertContentEquals(byteArrayOf(0, -1), listed.load())
    }

    @Test
    fun `missing and non directory roots report errors while absent roots may become available`(): Unit = runBlocking {
        val path = workspace.resolve("root")
        val root = nativeRoot(path.toString())
        assertFailsWith<NoSuchFileException> { root.list() }
        Files.createDirectory(path)
        assertTrue(root.list().isEmpty())
        Files.delete(path)
        assertFailsWith<NoSuchFileException> { root.list() }
        val file = Files.createFile(path)
        assertFailsWith<NotDirectoryException> { nativeRoot(file.toString()).list() }
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `an old root handle rejects a replacement at the same path`(): Unit = runBlocking {
        val root = rootWithProgram(byteArrayOf(1))
        val path = workspace.resolve("root")
        Files.move(path, workspace.resolve("original"))
        Files.createDirectory(path)

        assertFailsWith<NoSuchFileException> { root.list() }
        assertTrue(nativeRoot(path.toString()).list().isEmpty())
    }

    @Test
    fun `create rejects paths and only writes immediate children`(): Unit = runBlocking {
        val path = Files.createDirectory(workspace.resolve("root"))
        val root = nativeRoot(path.toString())
        for (name in listOf("", ".", "..", "../escape", "child/file", workspace.resolve("escape").toString())) {
            assertFailsWith<IllegalArgumentException>(name) { root.createFile(name) }
            assertFailsWith<IllegalArgumentException>(name) { root.createFolder(name) }
        }
        assertTrue(root.list().isEmpty())
        assertFalse(Files.exists(workspace.resolve("escape")))
        assertFailsWith<IllegalArgumentException> { nativeRoot("relative") }
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `symlink replacements are omitted and old handles cannot follow them`(): Unit = runBlocking {
        val root = rootWithProgram(byteArrayOf(1))
        val folder = assertIs<Folder>(root.list().single())
        val original = assertIs<File>(folder.list().single())
        val rootPath = workspace.resolve("root")
        val external = Files.createDirectory(workspace.resolve("external"))
        val externalFile = Files.write(external.resolve("P200.NC"), byteArrayOf(9))
        val originalPath = rootPath.resolve("jobs/P200.NC")
        Files.delete(originalPath)
        Files.createSymbolicLink(originalPath, externalFile)

        assertTrue(folder.list().isEmpty())
        assertFailsWith<AccessDeniedException> { original.load() }
        assertFailsWith<AccessDeniedException> { original.save(byteArrayOf(2)) }
        assertFailsWith<AccessDeniedException> { original.delete() }
        assertFailsWith<FileAlreadyExistsException> { folder.createFile(original.name) }
        assertContentEquals(byteArrayOf(9), Files.readAllBytes(externalFile))

        Files.delete(originalPath)
        Files.delete(originalPath.parent)
        Files.createSymbolicLink(originalPath.parent, external)
        assertTrue(root.list().isEmpty())
        assertFailsWith<AccessDeniedException> { folder.list() }
        assertFailsWith<AccessDeniedException> { folder.createFile("escape") }
        assertFailsWith<AccessDeniedException> { folder.createFolder("escape") }
        assertFalse(Files.exists(external.resolve("escape")))
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    fun `directory junctions do not expose their target through existing folder handles`(): Unit = runBlocking {
        val root = rootWithProgram(byteArrayOf(1))
        val folder = assertIs<Folder>(root.list().single())
        val rootPath = workspace.resolve("root")
        val jobs = rootPath.resolve("jobs")
        val external = Files.move(jobs, workspace.resolve("external"))
        val process = ProcessBuilder("cmd.exe", "/c", "mklink", "/J", jobs.toString(), external.toString())
            .redirectErrorStream(true).start()
        try {
            assertTrue(process.waitFor(10, TimeUnit.SECONDS))
            assertEquals(0, process.exitValue(), process.inputStream.bufferedReader().use { it.readText() })
            assertTrue(root.list().isEmpty())
            assertFailsWith<AccessDeniedException> { folder.createFile("escape") }
            assertFailsWith<AccessDeniedException> { folder.createFolder("escape") }
            assertFalse(Files.exists(external.resolve("escape")))
        } finally {
            process.destroyForcibly()
            Files.deleteIfExists(jobs)
        }
    }

    @Test
    fun `native metadata reflects filesystem write access`(): Unit = runBlocking {
        val file = Files.createFile(workspace.resolve("readonly.nc"))
        val posix = Files.getFileAttributeView(file, PosixFileAttributeView::class.java)
        val dos = Files.getFileAttributeView(file, DosFileAttributeView::class.java)
        if (posix != null) posix.setPermissions(PosixFilePermissions.fromString("r--r--r--"))
        else dos.setReadOnly(true)
        try {
            val listed = assertIs<File>(nativeRoot(workspace.toString()).list().single())
            assertEquals(Files.isWritable(file), listed.permissions.write)
            if (!listed.permissions.write) {
                assertFailsWith<AccessDeniedException> { listed.save(byteArrayOf(7)) }
            }
        } finally {
            if (posix != null) posix.setPermissions(PosixFilePermissions.fromString("rw-------"))
            else dos.setReadOnly(false)
        }
    }
}
