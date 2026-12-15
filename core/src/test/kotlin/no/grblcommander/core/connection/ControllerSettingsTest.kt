package no.grblcommander.core.connection

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import no.grblcommander.configuration.ConfigurationFile
import no.grblcommander.core.filesystem.NativeRootConfiguration
import no.grblcommander.core.filesystem.NativeRootSettings
import org.junit.jupiter.api.io.TempDir

class ControllerSettingsTest {
    @TempDir lateinit var directory: Path
    private val draft = ControllerEndpointDraft(
        ControllerEndpointDraft.Transport.TCP, "localhost", "4321",
        serialPort = "COM42", baudRate = "", postConnect = PostConnectActions(parameters = false),
    )
    private fun file() = ConfigurationFile("connection.json", directory)

    @Test fun `first load writes an editable form without selecting a controller`() = runBlocking {
        val settings = ControllerSettings(file())
        assertEquals(ControllerEndpointDraft(), settings.load())
        assertNull(settings.configuration.value)
        val template = checkNotNull(file().load())
        val form = Json.decodeFromString<ControllerEndpointRecord>(template)
        assertEquals("", form.serial.port)
        val serial = Json.encodeToString(form.copy(serial = form.serial.copy(port = "COM7")))
        file().save(serial)
        assertEquals(ControllerEndpointDraft(serialPort = "COM7"), ControllerSettings(file()).load())
        assertEquals(serial, file().load())
        file().save("incomplete")
        assertEquals(ControllerEndpointDraft(), settings.load())
        assertEquals("incomplete", file().load())
    }

    @Test fun `restart recreates only the deleted file`() = runBlocking {
        val rootsFile = ConfigurationFile("native-roots.json", directory)
        val roots = NativeRootSettings(rootsFile)
        roots.save(listOf(NativeRootConfiguration(2, "Jobs", directory.toString())))
        val editedRoots = checkNotNull(rootsFile.load())
        ControllerSettings(file()).load()
        roots.createIfMissing()
        assertEquals(editedRoots, rootsFile.load())
        assertTrue(Files.exists(directory.resolve("connection.json")))

        ControllerSettings(file()).save(draft)
        val editedConnection = checkNotNull(file().load())
        Files.delete(directory.resolve("native-roots.json"))
        roots.createIfMissing()
        assertEquals(draft, ControllerSettings(file()).load())
        assertEquals(editedConnection, file().load())
        assertTrue(Files.exists(directory.resolve("native-roots.json")))
        assertTrue(roots.load().isEmpty())
    }

    @Test fun `independent files retain inactive fields and accept manual edits on restart`() = runBlocking {
        val settings = ControllerSettings(file())
        assertEquals(ControllerEndpointDraft(), settings.load())
        assertNull(settings.configuration.value)
        settings.save(draft)
        val original = checkNotNull(file().load())
        val rootsFile = ConfigurationFile("native-roots.json", directory)
        val root = NativeRootConfiguration(3, "USB", directory.resolve("missing").toString())
        NativeRootSettings(rootsFile).save(listOf(root))
        assertEquals(original, file().load())
        val roots = checkNotNull(rootsFile.load())
        settings.save(draft.copy(tcpPort = "1234"))
        assertEquals(roots, rootsFile.load())

        file().save(original.replace("localhost", "cnc.local"))
        rootsFile.save(roots.replace("USB", "Programs"))
        val restarted = ControllerSettings(file())
        assertNull(restarted.configuration.value)
        val edited = draft.copy(host = "cnc.local")
        assertEquals(edited, restarted.load())
        assertEquals(edited.endpoint(), restarted.configuration.value)
        assertEquals(listOf(root.copy(label = "Programs")), NativeRootSettings(rootsFile).load())
    }

    @Test fun `old Properties records are not imported`() = runBlocking {
        for (version in 1..2) {
            val legacy = "version=$version\ntransport=TCP\nhost=localhost\nport=1234\n" +
                "post.reset=false\npost.firmware=BASIC\npost.parameters=true\npost.parser=true"
            file().save(legacy)
            val settings = ControllerSettings(file())
            assertEquals(ControllerEndpointDraft(), settings.load())
            assertNull(settings.configuration.value)
            assertEquals(legacy, file().load())
        }
        val roots = ConfigurationFile("native-roots.json", directory)
        assertTrue(NativeRootSettings(roots).load().isEmpty())
    }

    @Test fun `invalid loaded data clears endpoint and rejected edits preserve saved state`() = runBlocking {
        val settings = ControllerSettings(file())
        settings.save(draft)
        val record = file().load()
        assertFailsWith<IllegalArgumentException> { settings.save(draft.copy(tcpPort = "0")) }
        assertEquals(draft.endpoint(), settings.configuration.value)
        assertEquals(record, file().load())
        file().save("invalid")
        assertEquals(ControllerEndpointDraft(), settings.load())
        assertNull(settings.configuration.value)
    }

    @Test fun `I-O failures do not publish unsaved settings`() = runBlocking {
        val settings = ControllerSettings(file())
        settings.save(draft)
        val target = directory.resolve("connection.json")
        Files.delete(target)
        Files.createDirectory(target)
        Files.createFile(target.resolve("keep"))
        assertFailsWith<IOException> { settings.save(draft.copy(tcpPort = "1234")) }
        assertFailsWith<IOException> { settings.load() }
        assertEquals(draft, settings.savedDraft.value)
        assertEquals(draft.endpoint(), settings.configuration.value)
    }
}
