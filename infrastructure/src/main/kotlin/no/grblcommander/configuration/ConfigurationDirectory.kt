package no.grblcommander.configuration

import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path

/** A group of independently editable records under the per-user configuration root. */
class ConfigurationDirectory(name: String, root: Path = configurationDirectory()) {
    private val directory = root.resolve(name)

    fun file(name: String) = ConfigurationFile(name, directory)

    /** Lists direct regular files without creating the directory. Other I/O errors propagate. */
    fun fileNames(): List<String> = try {
        Files.list(directory).use { paths ->
            paths.filter { Files.isRegularFile(it) }.map { it.fileName.toString() }.sorted().toList()
        }
    } catch (_: NoSuchFileException) {
        emptyList()
    }
}
