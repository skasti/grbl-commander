package no.grblcommander.core.filesystem

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import no.grblcommander.configuration.NativeRootPreferences
import no.grblcommander.filesystem.Folder
import no.grblcommander.filesystem.nativefs.nativeRoot

data class NativeRootConfiguration(val slot: Int, val label: String, val directory: String)

data class NativeFileRoot(val slot: Int, val label: String, val folder: Folder)

/** Owns the three optional native root slots and their persisted configuration. */
class NativeRootSettings(private val preferences: NativeRootPreferences = NativeRootPreferences()) {
    private val configurationLock = Mutex()

    suspend fun load(): List<NativeFileRoot> = configurationLock.withLock {
        val configurations = withContext(Dispatchers.IO) { NativeRootRecord.decode(preferences.load()) }
        bind(configurations)
    }

    suspend fun save(configurations: List<NativeRootConfiguration>): List<NativeFileRoot> = configurationLock.withLock {
        val ordered = configurations.sortedBy { it.slot }
        val roots = bind(ordered)
        withContext(Dispatchers.IO) { preferences.save(NativeRootRecord.encode(ordered)) }
        roots
    }

    private suspend fun bind(configurations: List<NativeRootConfiguration>): List<NativeFileRoot> {
        require(configurations.all { it.slot in 1..3 && it.label.isNotBlank() }) {
            "Each native root needs a slot from 1 to 3 and a nonblank label"
        }
        require(configurations.distinctBy { it.slot }.size == configurations.size) {
            "Each native root needs a distinct slot"
        }
        return configurations.map { NativeFileRoot(it.slot, it.label, nativeRoot(it.directory)) }
    }
}
