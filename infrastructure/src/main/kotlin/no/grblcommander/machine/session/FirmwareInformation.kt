package no.grblcommander.machine.session

import java.util.Collections

/** Build information from the current session's correlated command replies. */
sealed interface FirmwareInformation {
    data object NotQueried : FirmwareInformation

    data class Unavailable(
        val reason: String,
        val partialReport: Report? = null,
    ) : FirmwareInformation

    /** Missing fields are unknown. An empty plugin list means an extended reply contained no plugin records. */
    data class Report(
        val name: String?,
        val version: String?,
        val options: Set<String>?,
        val plugins: List<FirmwarePlugin>?,
        val extended: Boolean,
    ) : FirmwareInformation
}

data class FirmwarePlugin(val name: String, val version: String)

private val pluginRecord = Regex("""(.+?) v(\S+)""")

internal fun parseBuildInformation(lines: List<String>, extended: Boolean): FirmwareInformation.Report? {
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
    if (name == null && version == null && options == null && plugins.isEmpty()) return null
    val reportedPlugins = when {
        plugins.isNotEmpty() -> Collections.unmodifiableList(plugins)
        extended && !sawPluginRecord -> emptyList()
        else -> null
    }
    return FirmwareInformation.Report(name, version, options, reportedPlugins, extended)
}
