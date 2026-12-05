package no.grblcommander.core.filesystem

import java.io.StringReader
import java.io.StringWriter
import java.util.Properties

internal object NativeRootRecord {
    fun decode(record: String?): List<NativeRootConfiguration> {
        if (record == null) return emptyList()
        val properties = Properties().apply { load(StringReader(record)) }
        require(properties.getProperty("version") == "1") { "Unsupported native root settings version" }
        return (1..3).mapNotNull { slot ->
            val label = properties.getProperty("root.$slot.label")
            val directory = properties.getProperty("root.$slot.directory")
            if (label == null && directory == null) return@mapNotNull null
            require(label != null && directory != null) { "Incomplete native root settings for slot $slot" }
            NativeRootConfiguration(slot, label, directory)
        }
    }

    fun encode(configurations: List<NativeRootConfiguration>): String {
        val properties = Properties().apply {
            setProperty("version", "1")
            for ((slot, label, directory) in configurations) {
                setProperty("root.$slot.label", label)
                setProperty("root.$slot.directory", directory)
            }
        }
        return StringWriter().also { properties.store(it, null) }.toString()
    }
}
