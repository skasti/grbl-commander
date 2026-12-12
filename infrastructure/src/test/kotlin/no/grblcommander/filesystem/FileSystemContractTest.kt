package no.grblcommander.filesystem

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

abstract class FileSystemContractTest {
    protected abstract suspend fun rootWithProgram(content: ByteArray): Folder

    @Test
    fun `browse to a file and load its bytes through the selected entry`() = runBlocking {
        val content = byteArrayOf(0, 0x0d, 0x0a, -1)
        val file = assertProgramListing(rootWithProgram(content), content.size.toLong())
        assertTrue(file.permissions.read)
        assertContentEquals(content, file.load())
    }
}

internal suspend fun assertProgramListing(root: Folder, size: Long): File {
    assertNull(root.folder)
    assertTrue(root.permissions.read)
    val jobs = assertIs<Folder>(root.list().single())
    assertEquals("jobs", jobs.name)
    assertSame(root, jobs.folder)

    val file = assertIs<File>(jobs.list().single())
    assertSame(jobs, file.folder)
    assertEquals("P200.NC", file.name)
    assertEquals(FileExtension.NC, file.extension)
    assertEquals(size, file.size)
    return file
}

class FakeFileSystemContractTest : FileSystemContractTest() {
    override suspend fun rootWithProgram(content: ByteArray): Folder {
        val root = FakeFolder("root", null)
        val jobs = FakeFolder("jobs", root)
        root.entries = listOf(jobs)
        jobs.entries = listOf(object : File {
            override val folder = jobs
            override val name = "P200.NC"
            override val extension = FileExtension("NC")
            override val size = content.size.toLong()
            override val modifiedAt = null
            override val permissions = Permissions(read = true, write = false, delete = false)

            override suspend fun load() = content.copyOf()
            override suspend fun save(content: ByteArray) = throw UnsupportedOperationException()
            override suspend fun delete() = throw UnsupportedOperationException()
        })
        return root
    }

    private class FakeFolder(override val name: String, override val folder: Folder?) : Folder {
        var entries = emptyList<FileSystemEntry>()
        override val permissions = Permissions(read = true, write = false, delete = false)
        override val modifiedAt = null

        override suspend fun list() = entries
        override suspend fun createFile(name: String, content: ByteArray) = throw UnsupportedOperationException()
        override suspend fun createFolder(name: String) = throw UnsupportedOperationException()
    }
}
