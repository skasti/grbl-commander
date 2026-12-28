package no.grblcommander.machine.settings

import java.util.Collections
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Live observations keyed by the controller's numeric setting IDs. */
interface MachineSettings {
    /** The same read-only flow for each lookup of [id], initially unknown until reported. */
    operator fun get(id: Int): StateFlow<MachineSetting>

    /** Immutable copy of reported settings. Looking up an ID does not add it to this map. */
    fun snapshot(): Map<Int, MachineSetting>

    companion object {
        val Empty: MachineSettings = MutableMachineSettings()
    }
}

internal class MutableMachineSettings : MachineSettings {
    private class Observation(initial: MachineSetting) {
        val state = MutableStateFlow(initial)
        val flow = state.asStateFlow()
    }

    private val reported = mutableMapOf<Int, MachineSetting>()
    private val observations = mutableMapOf<Int, Observation>()

    @Synchronized
    override fun get(id: Int): StateFlow<MachineSetting> =
        observations.getOrPut(id) { Observation(reported[id] ?: MachineSetting(id)) }.flow

    @Synchronized
    fun accept(line: String) {
        val setting = when {
            line.startsWith('$') -> parseValue(line)
            line.startsWith("[SETTING:") && line.endsWith(']') -> parseMetadata(line)
            line.startsWith("[SETTINGDESCR:") && line.endsWith(']') -> parseDescription(line)
            else -> null
        } ?: return
        reported[setting.id] = setting
        observations[setting.id]?.state?.value = setting
    }

    private fun parseValue(line: String): MachineSetting? {
        val separator = line.indexOf('=')
        if (separator < 2) return null
        val id = line.substring(1, separator).unsignedInt() ?: return null
        val value = line.substring(separator + 1)
        return reported[id]?.copy(value = value) ?: MachineSetting(id, value)
    }

    private fun parseDescription(line: String): MachineSetting? {
        val fields = line.substringAfter(':').dropLast(1).split('|', limit = 2)
        if (fields.size != 2) return null
        val id = fields[0].unsignedInt() ?: return null
        val text = fields[1].replace("\\n", "\n")
        return (reported[id] ?: MachineSetting(id)).copy(description = text.ifEmpty { null })
    }

    private fun parseMetadata(line: String): MachineSetting? {
        val fields = line.substringAfter(':').dropLast(1).split('|', limit = 11)
        if (fields.size < 8) return null
        val id = fields[0].unsignedInt() ?: return null
        fun field(index: Int) = fields.getOrNull(index)?.ifEmpty { null }
        val metadata = SettingMetadata(
            groupId = field(1)?.let { it.unsignedInt() ?: return null },
            unit = field(3),
            dataTypeCode = field(4)?.let { it.unsignedInt() ?: return null },
            format = field(5),
            minValue = field(6),
            maxValue = field(7),
            rebootRequired = field(8)?.let { it.flag() ?: return null },
            allowNull = field(9)?.let { it.flag() ?: return null },
        )
        return (reported[id] ?: MachineSetting(id)).copy(name = field(2), metadata = metadata)
    }

    @Synchronized
    override fun snapshot(): Map<Int, MachineSetting> = Collections.unmodifiableMap(reported.toMap())

    @Synchronized
    fun clear() {
        reported.clear()
        observations.toMap().forEach { (id, observation) -> observation.state.value = MachineSetting(id) }
    }
}

private fun String.unsignedInt(): Int? = if (all { it in '0'..'9' }) toIntOrNull() else null

private fun String.flag(): Boolean? = when (this) {
    "0" -> false
    "1" -> true
    else -> null
}
