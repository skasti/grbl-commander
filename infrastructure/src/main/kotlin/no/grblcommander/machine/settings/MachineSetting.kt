package no.grblcommander.machine.settings

/** One controller setting. Null fields are unknown, while an empty value is reported text. */
data class MachineSetting(
    val id: Int,
    val value: String? = null,
    val name: String? = null,
    val description: String? = null,
    val metadata: SettingMetadata? = null,
)
