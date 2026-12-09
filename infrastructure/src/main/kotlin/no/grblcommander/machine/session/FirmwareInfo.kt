package no.grblcommander.machine.session

import java.util.Collections

/** A snapshot of build information observed on the current session. */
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

    /** Missing fields are unknown. The plugin list contains the entries observed so far. */
    data class Report(
        override val name: String?,
        override val version: String?,
        override val options: Set<String>?,
        override val plugins: List<FirmwarePlugin>?,
    ) : FirmwareInfo
}

data class FirmwarePlugin(val name: String, val version: String)

/** Mutable observations owned by the session and accessed under its gate. */
internal class MutableFirmwareInfo {
    private var name: String? = null
    private var version: String? = null
    private var options: Set<String>? = null
    private val plugins = linkedMapOf<String, FirmwarePlugin>()

    fun accept(line: String) {
        if (!line.endsWith(']')) return
        val value = line.substringAfter(':').dropLast(1).trim()
        when (line.substringBefore(':')) {
            "[FIRMWARE" -> if (value.isNotEmpty()) name = value
            "[VER" -> value.substringBefore(':').trim().takeIf { it.isNotEmpty() }?.let { version = it }
            "[NEWOPT" -> options = Collections.unmodifiableSet(
                value.split(',').map(String::trim).filter(String::isNotEmpty).toSet(),
            )
            "[PLUGIN" -> pluginRecord.matchEntire(value)?.destructured?.let { (plugin, pluginVersion) ->
                plugins[plugin] = FirmwarePlugin(plugin, pluginVersion)
            }
        }
    }

    fun snapshot(): FirmwareInfo {
        if (name == null && version == null && options == null && plugins.isEmpty()) return FirmwareInfo.NotQueried
        return FirmwareInfo.Report(
            name = name,
            version = version,
            options = options,
            plugins = if (plugins.isEmpty()) null else Collections.unmodifiableList(plugins.values.toList()),
        )
    }

    fun clear() {
        name = null
        version = null
        options = null
        plugins.clear()
    }
}

private val pluginRecord = Regex("""(.+?) v(\S+)""")
