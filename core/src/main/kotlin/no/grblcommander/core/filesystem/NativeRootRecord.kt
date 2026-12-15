package no.grblcommander.core.filesystem

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
internal data class NativeRootRecord(val version: Int, val roots: List<NativeRootConfiguration>) {
    companion object {
        private const val VERSION = 1
        private val json = Json { prettyPrint = true }

        fun decode(record: String?): List<NativeRootConfiguration> {
            if (record == null) return emptyList()
            val saved = json.decodeFromString<NativeRootRecord>(record)
            require(saved.version == VERSION) { "Unsupported native root settings version" }
            return saved.roots.sortedBy { it.slot }
        }

        fun encode(configurations: List<NativeRootConfiguration>): String =
            json.encodeToString(NativeRootRecord(VERSION, configurations))
    }
}
