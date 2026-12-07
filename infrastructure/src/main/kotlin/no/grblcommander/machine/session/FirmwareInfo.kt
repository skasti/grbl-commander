package no.grblcommander.machine.session

import java.util.Collections

/** Build information from the current session's correlated command replies. */
sealed interface FirmwareInfo {
    val name: String?
    val version: String?
    val options: Set<String>?
    val plugins: List<FirmwarePlugin>?

    data object NotQueried : FirmwareInfo {
        override val name: String? = null
        override val version: String? = null
        override val options: Set<String>? = null
        override val plugins: List<FirmwarePlugin>? = null
    }

    data class Unavailable(
        val reason: String,
        val partialReport: Report? = null,
    ) : FirmwareInfo {
        override val name: String? get() = unavailable()
        override val version: String? get() = unavailable()
        override val options: Set<String>? get() = unavailable()
        override val plugins: List<FirmwarePlugin>? get() = unavailable()

        private fun unavailable(): Nothing = throw IllegalStateException(reason)
    }

    /** Missing fields are unknown. An empty plugin list means an extended reply contained no plugin records. */
    data class Report(
        override val name: String?,
        override val version: String?,
        override val options: Set<String>?,
        override val plugins: List<FirmwarePlugin>?,
    ) : FirmwareInfo {
        internal val extended: Boolean get() = options != null || plugins != null
    }
}

data class FirmwarePlugin(val name: String, val version: String)

private val pluginRecord = Regex("""(.+?) v(\S+)""")

internal fun parseBuildInformation(lines: List<String>): FirmwareInfo.Report? {
    var name: String? = null
    var version: String? = null
    var options: Set<String>? = null
    val plugins = mutableListOf<FirmwarePlugin>()
    var sawPluginRecord = false
    for (line in lines) {
        val key = line.substringBefore(':').removeSuffix("]")
        if (key == "[PLUGIN") sawPluginRecord = true
        if (!line.endsWith(']') || ':' !in line) continue
        val value = line.substringAfter(':').dropLast(1).trim()
        when (key) {
            "[FIRMWARE" -> if (value.isNotEmpty()) name = value
            "[VER" -> value.substringBefore(':').trim().takeIf { it.isNotEmpty() }?.let { version = it }
            "[NEWOPT" -> options = Collections.unmodifiableSet(
                value.split(',').map(String::trim).filter(String::isNotEmpty).toSet(),
            )
            "[PLUGIN" -> pluginRecord.matchEntire(value)?.destructured?.let { (plugin, pluginVersion) ->
                plugins += FirmwarePlugin(plugin, pluginVersion)
            }
        }
    }
    // grblHAL starts its build report with VER. A standalone tag is insufficient
    // to attribute the surrounding information lines to a build report.
    if (version == null) return null
    val reportedPlugins = when {
        plugins.isNotEmpty() -> Collections.unmodifiableList(plugins)
        options != null && !sawPluginRecord -> emptyList()
        else -> null
    }
    return FirmwareInfo.Report(name, version, options, reportedPlugins)
}
