package no.grblcommander.core.filesystem

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import no.grblcommander.configuration.ConfigurationFile
import no.grblcommander.configuration.ConfigurationStorage
import no.grblcommander.filesystem.Folder
import no.grblcommander.filesystem.nativefs.nativeRoot
import no.grblcommander.filesystem.nativefs.validateNativeRootDirectory

@Serializable
data class NativeRootConfiguration(val slot: Int, val label: String, val directory: String) {
    suspend fun folder(): Folder = nativeRoot(directory, label)
}

/** Owns the three optional native root slots and their persisted configuration. */
class NativeRootSettings(private val storage: ConfigurationStorage = ConfigurationFile("native-roots.json")) {
    private val configurationLock = Mutex()

    suspend fun load(): List<NativeRootConfiguration> = configurationLock.withLock {
        val configurations = withContext(Dispatchers.IO) { NativeRootRecord.decode(storage.load()) }
        validate(configurations)
        configurations
    }

    suspend fun save(configurations: List<NativeRootConfiguration>): Unit = configurationLock.withLock {
        val ordered = configurations.sortedBy { it.slot }
        validate(ordered)
        withContext(Dispatchers.IO) { storage.save(NativeRootRecord.encode(ordered)) }
    }

    private fun validate(configurations: List<NativeRootConfiguration>) {
        require(configurations.all { it.slot in 1..3 && it.label.isNotBlank() }) {
            "Each native root needs a slot from 1 to 3 and a nonblank label"
        }
        require(configurations.distinctBy { it.slot }.size == configurations.size) {
            "Each native root needs a distinct slot"
        }
        configurations.forEach { validateNativeRootDirectory(it.directory) }
    }
}
