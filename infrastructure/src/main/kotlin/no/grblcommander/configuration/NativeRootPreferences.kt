package no.grblcommander.configuration

import java.util.prefs.Preferences

/** JVM storage for the opaque native-root settings record owned by core. */
class NativeRootPreferences(preferences: Preferences? = null) {
    private val preferences by lazy { preferences ?: Preferences.userRoot().node("no/grblcommander/filesystem") }

    fun load(): String? = preferences.get(KEY, null)

    fun save(record: String) {
        require(record.length <= Preferences.MAX_VALUE_LENGTH) { "Native root settings are too long to save" }
        preferences.put(KEY, record)
        preferences.flush()
    }

    private companion object { const val KEY = "native-roots" }
}
