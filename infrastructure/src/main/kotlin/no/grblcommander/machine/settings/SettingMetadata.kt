package no.grblcommander.machine.settings

/** Fields from a SETTING record. Bounds and format retain their controller representation. */
data class SettingMetadata(
    val groupId: Int?,
    val unit: String?,
    val dataTypeCode: Int?,
    val format: String?,
    val minValue: String?,
    val maxValue: String?,
    val rebootRequired: Boolean?,
    val allowNull: Boolean?,
) {
    /** Unknown firmware codes remain available through [dataTypeCode]. */
    val dataType: SettingDataType? get() = SettingDataType.entries.firstOrNull { it.code == dataTypeCode }
}

enum class SettingDataType(val code: Int) {
    BOOLEAN(0),
    BITFIELD(1),
    EXTENDED_BITFIELD(2),
    RADIO_BUTTONS(3),
    AXIS_MASK(4),
    INTEGER(5),
    DECIMAL(6),
    STRING(7),
    PASSWORD(8),
    IPV4(9),
}
