package no.grblcommander.machine.firmware

import java.util.Collections
import no.grblcommander.machine.protocol.Axis

/** A snapshot of build information observed on the current session. */
sealed interface FirmwareInfo {
    val name: String?
    val version: String?
    val options: Set<FirmwareOption<*>>
    val plugins: List<FirmwarePlugin>?
    /** WCS codes observed in offset records, in first-seen order. */
    val supportedWCOs: List<String>?
    val axes: List<String>
    val auxIO: AuxIO?

    /** Unknown words retain their slots in position reports and rotary masks. */
    val reportedAxes: List<ReportedAxis>
        get() = axes.mapIndexed(::ReportedAxis)

    fun coordinate(axis: Axis, position: List<Double>?): Double? =
        reportedAxes.firstOrNull { it.axis == axis }?.coordinate(position)

    /** Returns whether [option] has the Boolean value `true`. */
    fun enabled(option: OptionKey): Boolean = this.option<Boolean>(option) == true

    data object NotQueried : FirmwareInfo {
        override val name: String? = null
        override val version: String? = null
        override val options: Set<FirmwareOption<*>> = emptySet()
        override val plugins: List<FirmwarePlugin>? = null
        override val supportedWCOs: List<String>? = null
        override val axes: List<String> = emptyList()
        override val auxIO: AuxIO? = null
    }

    /** Missing fields are unknown. The plugin list contains the entries observed so far. */
    data class Report(
        override val name: String?,
        override val version: String?,
        override val options: Set<FirmwareOption<*>>,
        override val plugins: List<FirmwarePlugin>?,
        override val axes: List<String> = emptyList(),
        override val auxIO: AuxIO? = null,
        override val supportedWCOs: List<String>? = null,
    ) : FirmwareInfo
}

data class ReportedAxis(val index: Int, val label: String) {
    val axis: Axis? = Axis.fromWord(label)

    fun coordinate(position: List<Double>?): Double? = position?.getOrNull(index)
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
    private var axes: List<String> = emptyList()
    private var auxIO: AuxIO? = null
    private val plugins = linkedMapOf<String, FirmwarePlugin>()
    private val supportedWCOs = linkedSetOf<String>()

    fun registerWCS(code: String) {
        supportedWCOs.add(code)
    }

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
                    val assignedValue = token.substringAfter('=').trim()
                    entries[key] = when {
                        '=' !in token -> FirmwareOption(key, true)
                        key == OptionKey.AutomaticToolChanger -> FirmwareOption(key, assignedValue != "0")
                        else -> FirmwareOption(key, assignedValue)
                    }
                }
            }
            "[AXS" -> {
                val count = value.substringBefore(':').trim().toIntOrNull()
                val letters = value.substringAfter(':', "").trim()
                if (letters.isNotEmpty() && letters.length == count && letters.all { it in 'A'..'Z' } &&
                    letters.toSet().size == count
                ) {
                    axes = Collections.unmodifiableList(letters.map(Char::toString))
                }
            }
            "[AUX IO" -> {
                val fields = value.split(',')
                if (fields.size != 4) return
                val counts = fields.mapNotNull { it.trim().toIntOrNull()?.takeIf { count -> count >= 0 } }
                if (counts.size != fields.size) return
                val (digitalInputs, digitalOutputs, analogInputs, analogOutputs) = counts
                auxIO = AuxIO(digitalInputs, digitalOutputs, analogInputs, analogOutputs)
            }
            "[PLUGIN" -> pluginRecord.matchEntire(value)?.destructured?.let { (plugin, pluginVersion) ->
                plugins[plugin] = FirmwarePlugin(plugin, pluginVersion)
            }
        }
    }

    private fun optionEntries(): MutableMap<OptionKey, FirmwareOption<*>> =
        options ?: linkedMapOf<OptionKey, FirmwareOption<*>>().also { options = it }

    fun snapshot(): FirmwareInfo {
        if (name == null && version == null && options == null && plugins.isEmpty() &&
            axes.isEmpty() && auxIO == null && supportedWCOs.isEmpty()
        ) {
            return FirmwareInfo.NotQueried
        }
        return FirmwareInfo.Report(
            name = name,
            version = version,
            options = Collections.unmodifiableSet(options?.values.orEmpty().toSet()),
            plugins = if (plugins.isEmpty()) null else Collections.unmodifiableList(plugins.values.toList()),
            supportedWCOs = if (supportedWCOs.isEmpty()) null else Collections.unmodifiableList(supportedWCOs.toList()),
            axes = axes,
            auxIO = auxIO,
        )
    }

    fun clear() {
        name = null
        version = null
        options = null
        axes = emptyList()
        auxIO = null
        plugins.clear()
        supportedWCOs.clear()
    }
}

private val optNumberKeys = listOf(OptionKey.PlannerBufferSize, OptionKey.RxBufferSize, OptionKey.AxisCount, OptionKey.ToolCount)
private val pluginRecord = Regex("""(.+?) v(\S+)""")
