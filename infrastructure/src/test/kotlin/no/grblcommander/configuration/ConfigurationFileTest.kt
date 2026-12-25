package no.grblcommander.configuration

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import org.junit.jupiter.api.io.TempDir

class ConfigurationFileTest {
    @TempDir lateinit var home: Path

    @Test fun `select platform directory and ignore relative XDG paths`() {
        val base = home.resolve("custom")
        val env = mapOf("LOCALAPPDATA" to base.toString(), "XDG_CONFIG_HOME" to base.toString())
        assertEquals(base.resolve("GRBL Commander"), configurationDirectory(true, home, env))
        assertEquals(base.resolve("grbl-commander"), configurationDirectory(false, home, env))
        assertEquals(home.resolve("AppData/Local/GRBL Commander"), configurationDirectory(true, home, emptyMap()))
        assertEquals(home.resolve("AppData/Local/GRBL Commander"),
            configurationDirectory(true, home, mapOf("LOCALAPPDATA" to "relative")))
        for (envValue in listOf(emptyMap(), mapOf("XDG_CONFIG_HOME" to "relative"))) {
            assertEquals(home.resolve(".config/grbl-commander"), configurationDirectory(false, home, envValue))
        }
    }

    @Test fun `missing reads create nothing and large UTF-8 records survive replacement`() {
        val dir = home.resolve("settings")
        val file = ConfigurationFile("test.json", dir)
        assertNull(file.load())
        assertFalse(Files.exists(dir))
        file.save("first")
        val large = "æøå".repeat(9000)
        file.save(large)
        assertEquals(large, ConfigurationFile("test.json", dir).load())
        assertEquals(listOf(dir.resolve("test.json")), Files.list(dir).use { it.toList() })
    }

    @Test fun `storage errors propagate and failed replacement cleans up temporary file`() {
        val target = Files.createDirectory(home.resolve("test.json"))
        Files.createFile(target.resolve("keep"))
        val file = ConfigurationFile("test.json", home)
        assertFailsWith<IOException> { file.load() }
        assertFailsWith<IOException> { file.save("record") }
        assertEquals(listOf(target), Files.list(home).use { it.toList() })
    }
}
