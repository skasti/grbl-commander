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
        val setting = parseSetting(line) ?: return
        reported[setting.id] = setting
        observations[setting.id]?.state?.value = setting
    }

    @Synchronized
    override fun snapshot(): Map<Int, MachineSetting> = Collections.unmodifiableMap(reported.toMap())

    @Synchronized
    fun clear() {
        reported.clear()
        observations.toMap().forEach { (id, observation) -> observation.state.value = MachineSetting(id) }
    }
}

private fun parseSetting(line: String): MachineSetting? {
    if (!line.startsWith('$')) return null
    val separator = line.indexOf('=')
    if (separator < 2) return null

    val key = line.substring(1, separator)
    if (!key.all { it in '0'..'9' }) return null
    val id = key.toIntOrNull() ?: return null
    return MachineSetting(id, line.substring(separator + 1))
}
