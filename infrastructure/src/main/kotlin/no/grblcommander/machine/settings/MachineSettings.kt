package no.grblcommander.machine.settings

import java.util.Collections

/** Immutable observations keyed by the controller's numeric setting IDs. */
class MachineSettings internal constructor(settings: Map<Int, MachineSetting>) : Iterable<MachineSetting> {
    private val entries = Collections.unmodifiableMap(settings.toMap())

    val size: Int get() = entries.size

    operator fun get(id: Int): MachineSetting? = entries[id]

    operator fun contains(id: Int): Boolean = id in entries

    override fun iterator(): Iterator<MachineSetting> = entries.values.iterator()

    companion object {
        val Empty = MachineSettings(emptyMap())
    }
}

internal class MutableMachineSettings {
    private val settings = mutableMapOf<Int, MachineSetting>()
    private var cached: MachineSettings? = MachineSettings.Empty

    fun accept(line: String) {
        val setting = parseSetting(line) ?: return
        if (settings.put(setting.id, setting) != setting) cached = null
    }

    fun snapshot(): MachineSettings =
        cached ?: MachineSettings(settings).also { cached = it }

    fun clear() {
        settings.clear()
        cached = MachineSettings.Empty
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
