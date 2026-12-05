package no.grblcommander.core.filesystem

import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.util.UUID
import java.util.prefs.Preferences
import kotlinx.coroutines.runBlocking
import no.grblcommander.configuration.NativeRootPreferences
import no.grblcommander.filesystem.File
import org.junit.jupiter.api.io.TempDir
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

class NativeRootSettingsTest {
    @TempDir lateinit var workspace: Path

    @Test
    fun `three named slots survive a fresh settings instance`() = withPreferences { node ->
        val path = Files.createDirectory(workspace.resolve("G-code æ"))
        val other = Files.createDirectory(workspace.resolve("macros"))
        val missing = workspace.resolve("removable storage")
        Files.write(path.resolve("P200.NC"), byteArrayOf(1, -1))
        val configurations = listOf(
            NativeRootConfiguration(3, "USB", missing.toString()),
            NativeRootConfiguration(1, "G-code : æ", path.toString()),
            NativeRootConfiguration(2, "Macros", other.toString()),
        )

        assertTrue(NativeRootSettings(NativeRootPreferences(node)).load().isEmpty())
        NativeRootSettings(NativeRootPreferences(node)).save(configurations)
        val reopened = Preferences.userRoot().node(node.absolutePath())
        val roots = NativeRootSettings(NativeRootPreferences(reopened)).load()

        assertEquals(listOf(1, 2, 3), roots.map { it.slot })
        assertEquals(listOf("G-code : æ", "Macros", "USB"), roots.map { it.label })
        val file = assertIs<File>(roots.first().folder.list().single())
        assertContentEquals(byteArrayOf(1, -1), file.load())
        assertTrue(roots[1].folder.list().isEmpty())
        assertFailsWith<NoSuchFileException> { roots[2].folder.list() }
        Files.createDirectory(missing)
        assertTrue(roots[2].folder.list().isEmpty())
    }

    @Test
    fun `invalid updates preserve saved settings and gaps in slot assignments`() = withPreferences { node ->
        val settings = NativeRootSettings(NativeRootPreferences(node))
        val valid = NativeRootConfiguration(3, "Programs", workspace.toString())
        settings.save(listOf(valid))
        assertFailsWith<IllegalArgumentException> { settings.save(listOf(valid, valid)) }
        assertFailsWith<IllegalArgumentException> { settings.save(listOf(valid.copy(slot = 4))) }
        assertFailsWith<IllegalArgumentException> { settings.save(listOf(valid.copy(label = " "))) }
        assertFailsWith<IllegalArgumentException> { settings.save(listOf(valid.copy(directory = "relative"))) }
        assertEquals(3, settings.load().single().slot)
        settings.save(emptyList())
        assertTrue(settings.load().isEmpty())
    }

    @Test
    fun `corrupt and unsupported records report a settings error`() = withPreferences { node ->
        val preferences = NativeRootPreferences(node)
        val settings = NativeRootSettings(preferences)
        preferences.save("version=1\nroot.1.label=Programs")
        assertFailsWith<IllegalArgumentException> { settings.load() }
        preferences.save("version=2")
        assertFailsWith<IllegalArgumentException> { settings.load() }
    }

    private fun withPreferences(test: suspend (Preferences) -> Unit) = runBlocking {
        val node = Preferences.userRoot().node("no/grblcommander/tests/${UUID.randomUUID()}")
        try {
            test(node)
        } finally {
            node.removeNode()
            Preferences.userRoot().flush()
        }
    }
}
