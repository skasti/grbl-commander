package no.grblcommander.configuration

/** Storage for one opaque text record. Only an absent record returns null. */
interface ConfigurationStorage {
    fun load(): String?
    fun createIfMissing(record: String)
    fun save(record: String)
}
