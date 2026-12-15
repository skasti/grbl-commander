package no.grblcommander.core.filesystem

import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import no.grblcommander.configuration.ConfigurationFile
import no.grblcommander.filesystem.File
import org.junit.jupiter.api.io.TempDir

class NativeRootSettingsTest {
    @TempDir lateinit var workspace: Path

    @Test
    fun `startup creates three editable slots and preserves existing files`() = runBlocking<Unit> {
        val storage = ConfigurationFile("native-roots.json", workspace.resolve("settings"))
        val settings = NativeRootSettings(storage)
        settings.createIfMissing()
        val slots = NativeRootRecord.decode(checkNotNull(storage.load()))
        assertEquals((1..3).map { NativeRootConfiguration(it, "", "") }, slots)
        assertTrue(settings.load().isEmpty())

        val root = NativeRootConfiguration(2, "Jobs", workspace.resolve("absent").toString())
        val edited = NativeRootRecord.encode(listOf(slots.first(), root, slots.last()))
        storage.save(edited)
        settings.createIfMissing()
        assertEquals(edited, storage.load())
        assertEquals(listOf(root), settings.load())
        storage.save(NativeRootRecord.encode(listOf(root.copy(directory = ""))))
        assertFailsWith<IllegalArgumentException> { settings.load() }
        storage.save("incomplete")
        settings.createIfMissing()
        assertEquals("incomplete", storage.load())
    }

    @Test
    fun `three named slots survive a fresh settings instance`() = runBlocking<Unit> {
        val path = Files.createDirectory(workspace.resolve("G-code æ"))
        val other = Files.createDirectory(workspace.resolve("macros"))
        val missing = workspace.resolve("removable storage")
        Files.write(path.resolve("P200.NC"), byteArrayOf(1, -1))
        val configurations = listOf(
            NativeRootConfiguration(3, "USB", missing.toString()),
            NativeRootConfiguration(1, "G-code : æ", path.toString()),
            NativeRootConfiguration(2, "Macros", other.toString()),
        )

        assertTrue(NativeRootSettings(ConfigurationFile("native-roots.json", workspace)).load().isEmpty())
        NativeRootSettings(ConfigurationFile("native-roots.json", workspace)).save(configurations)
        val restored = NativeRootSettings(ConfigurationFile("native-roots.json", workspace)).load()

        assertEquals(configurations.sortedBy { it.slot }, restored)
        val root = restored.first().folder()
        assertEquals("G-code : æ", root.name)
        assertTrue(root.permissions.write)
        val file = assertIs<File>(root.list().single())
        assertContentEquals(byteArrayOf(1, -1), file.load())
        assertTrue(restored[1].folder().list().isEmpty())
        val unavailable = restored[2].folder()
        assertEquals("USB", unavailable.name)
        assertEquals(false, unavailable.permissions.write)
        assertFailsWith<NoSuchFileException> { unavailable.list() }
        Files.createDirectory(missing)
        assertTrue(unavailable.list().isEmpty())
        assertTrue(restored[2].folder().permissions.write)
    }

    @Test
    fun `folder resolves the directory after the configuration was saved and loaded`() = runBlocking<Unit> {
        val settings = NativeRootSettings(ConfigurationFile("native-roots.json", workspace))
        val directory = Files.createDirectory(workspace.resolve("programs"))
        val configuration = NativeRootConfiguration(1, "Programs", directory.toString())
        settings.save(listOf(configuration))
        val restored = settings.load().single()

        Files.move(directory, workspace.resolve("previous"))
        Files.createDirectory(directory)
        Files.write(directory.resolve("new.nc"), byteArrayOf(1))

        val folder = restored.folder()
        assertNull(folder.folder)
        assertEquals("new.nc", folder.list().single().name)
    }

    @Test
    fun `invalid updates preserve saved settings and gaps in slot assignments`() = runBlocking<Unit> {
        val settings = NativeRootSettings(ConfigurationFile("native-roots.json", workspace))
        val valid = NativeRootConfiguration(3, "Programs", workspace.toString())
        settings.save(listOf(valid))
        assertFailsWith<IllegalArgumentException> { settings.save(listOf(valid, valid)) }
        assertFailsWith<IllegalArgumentException> { settings.save(listOf(valid.copy(slot = 4))) }
        assertFailsWith<IllegalArgumentException> { settings.save(listOf(valid.copy(label = " "))) }
        assertFailsWith<IllegalArgumentException> { settings.save(listOf(valid.copy(directory = "relative"))) }
        assertFailsWith<IllegalArgumentException> {
            settings.save(listOf(valid.copy(directory = workspace.resolve("..").toString())))
        }
        assertEquals(listOf(valid), settings.load())
        settings.save(emptyList())
        assertTrue(settings.load().isEmpty())
    }

    @Test
    fun `corrupt and unsupported records report a settings error`() = runBlocking<Unit> {
        val storage = ConfigurationFile("native-roots.json", workspace)
        val settings = NativeRootSettings(storage)
        storage.save("""{"version":1,"roots":[{"label":"Programs"}]}""")
        assertFailsWith<IllegalArgumentException> { settings.load() }
        storage.save("""{"version":2,"roots":[]}""")
        assertFailsWith<IllegalArgumentException> { settings.load() }
        storage.save(NativeRootRecord.encode(listOf(NativeRootConfiguration(1, "Programs", "relative"))))
        assertFailsWith<IllegalArgumentException> { settings.load() }
    }
}
