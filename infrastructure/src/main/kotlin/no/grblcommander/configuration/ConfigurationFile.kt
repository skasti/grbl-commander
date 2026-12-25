package no.grblcommander.configuration

import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.CREATE_NEW

class ConfigurationFile(filename: String, directory: Path = configurationDirectory()) : ConfigurationStorage {
    private val path = directory.resolve(filename)

    override fun load(): String? = try {
        Files.readString(path)
    } catch (_: NoSuchFileException) {
        null
    }

    override fun createIfMissing(record: String) {
        if (Files.exists(path)) return
        Files.createDirectories(path.parent)
        try {
            Files.writeString(path, record, CREATE_NEW)
        } catch (_: FileAlreadyExistsException) {
            // Another writer created the file first. Preserve its contents.
        }
    }

    override fun save(record: String) {
        val directory = Files.createDirectories(path.parent)
        val temporary = Files.createTempFile(directory, path.fileName.toString(), ".tmp")
        try {
            Files.writeString(temporary, record)
            try {
                Files.move(temporary, path, ATOMIC_MOVE, REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temporary, path, REPLACE_EXISTING)
            }
        } finally {
            Files.deleteIfExists(temporary)
        }
    }
}

/** Resolves the per-user settings root without creating it. */
internal fun configurationDirectory(
    windows: Boolean = System.getProperty("os.name").startsWith("Windows"),
    home: Path = Path.of(System.getProperty("user.home")),
    environment: Map<String, String> = System.getenv(),
): Path {
    fun absolute(name: String) = environment[name]?.let { Path.of(it) }?.takeIf { it.isAbsolute }
    return if (windows) {
        (absolute("LOCALAPPDATA") ?: home.resolve("AppData/Local")).resolve("GRBL Commander")
    } else {
        (absolute("XDG_CONFIG_HOME") ?: home.resolve(".config")).resolve("grbl-commander")
    }
}
