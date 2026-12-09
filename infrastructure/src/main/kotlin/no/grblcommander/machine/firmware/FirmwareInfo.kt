package no.grblcommander.machine.firmware

import java.util.Collections

/** A snapshot of build information observed on the current session. */
sealed interface FirmwareInfo {
    val name: String?
    val version: String?
    val options: Set<FirmwareOption<*>>
    val plugins: List<FirmwarePlugin>?
    val axes: Set<String>
    val auxIO: List<String>

    /** Returns whether [option] has the Boolean value `true`. */
    fun enabled(option: OptionKey): Boolean = this.option<Boolean>(option) == true

    data object NotQueried : FirmwareInfo {
        override val name: String? = null
        override val version: String? = null
        override val options: Set<FirmwareOption<*>> = emptySet()
        override val plugins: List<FirmwarePlugin>? = null
        override val axes: Set<String> = emptySet()
        override val auxIO: List<String> = emptyList()
    }

    /** Missing fields are unknown. The plugin list contains the entries observed so far. */
    data class Report(
        override val name: String?,
        override val version: String?,
        override val options: Set<FirmwareOption<*>>,
        override val plugins: List<FirmwarePlugin>?,
        override val axes: Set<String> = emptySet(),
        override val auxIO: List<String> = emptyList(),
    ) : FirmwareInfo
}

/** Returns the observed value for [key] when it has the requested type. */
inline fun <reified ValueType> FirmwareInfo.option(key: OptionKey): ValueType? =
    options.firstOrNull { it.key == key }?.value as? ValueType

data class FirmwarePlugin(val name: String, val version: String)

/** Mutable observations owned by the session and accessed under its gate. */
internal class MutableFirmwareInfo {
    private var name: String? = null
    private var version: String? = null
    private var options: MutableMap<OptionKey, FirmwareOption<*>>? = null
    private var axes: Set<String> = emptySet()
    private var auxIO: List<String> = emptyList()
    private val plugins = linkedMapOf<String, FirmwarePlugin>()

    fun accept(line: String) {
        if (!line.endsWith(']')) return
        val value = line.substringAfter(':').dropLast(1).trim()
        when (line.substringBefore(':')) {
            "[FIRMWARE" -> if (value.isNotEmpty()) name = value
            "[VER" -> value.substringBefore(':').trim().takeIf { it.isNotEmpty() }?.let { version = it }
            "[OPT" -> {
                val entries = optionEntries()
                entries.keys.removeAll { it is OptionKey.OptFlag }
                val fields = value.split(',')
                for (flag in fields.first().trim()) {
                    val key = OptionKey.flag(flag.toString())
                    entries[key] = FirmwareOption(key, true)
                }
                for (key in optNumberKeys) {
                    val number = fields.getOrNull(key.index)?.trim()?.toIntOrNull()
                    if (number != null && number >= 0) entries[key] = FirmwareOption(key, number)
                }
            }
            "[NEWOPT" -> {
                val entries = optionEntries()
                entries.keys.removeAll { it is OptionKey.NewOpt }
                for (token in value.split(',')) {
                    val code = token.substringBefore('=').trim()
                    if (code.isEmpty()) continue
                    val key = OptionKey.newOpt(code)
                    val option = if ('=' in token) FirmwareOption(key, token.substringAfter('=').trim())
                    else FirmwareOption(key, true)
                    entries[key] = option
                }
            }
            "[AXS" -> {
                val count = value.substringBefore(':').trim().toIntOrNull()
                val letters = value.substringAfter(':', "").trim()
                if (letters.isNotEmpty() && letters.length == count && letters.all { it in 'A'..'Z' }) {
                    val reportedAxes = letters.map(Char::toString).toSet()
                    if (reportedAxes.size == count) axes = Collections.unmodifiableSet(reportedAxes)
                }
            }
            "[AUX IO" -> {
                val fields = value.split(',').map(String::trim)
                if (fields.all(String::isNotEmpty)) auxIO = Collections.unmodifiableList(fields)
            }
            "[PLUGIN" -> pluginRecord.matchEntire(value)?.destructured?.let { (plugin, pluginVersion) ->
                plugins[plugin] = FirmwarePlugin(plugin, pluginVersion)
            }
        }
    }

    private fun optionEntries(): MutableMap<OptionKey, FirmwareOption<*>> =
        options ?: linkedMapOf<OptionKey, FirmwareOption<*>>().also { options = it }

    fun snapshot(): FirmwareInfo {
        if (name == null && version == null && options == null && plugins.isEmpty() && axes.isEmpty() && auxIO.isEmpty()) {
            return FirmwareInfo.NotQueried
        }
        return FirmwareInfo.Report(
            name = name,
            version = version,
            options = Collections.unmodifiableSet(options?.values.orEmpty().toSet()),
            plugins = if (plugins.isEmpty()) null else Collections.unmodifiableList(plugins.values.toList()),
            axes = axes,
            auxIO = auxIO,
        )
    }

    fun clear() {
        name = null
        version = null
        options = null
        axes = emptySet()
        auxIO = emptyList()
        plugins.clear()
    }
}

private val optNumberKeys = listOf(OptionKey.PlannerBufferSize, OptionKey.RxBufferSize, OptionKey.AxisCount, OptionKey.ToolCount)
private val pluginRecord = Regex("""(.+?) v(\S+)""")
