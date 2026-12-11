package no.grblcommander.machine.firmware

data class FirmwareOption<out ValueType>(val key: OptionKey, val value: ValueType)

/** An option's location in a firmware report. The description is display metadata. */
sealed class OptionKey(val source: String, val description: String?) {
    abstract val index: Int?
    abstract val code: String?

    class OptFlag(override val code: String, description: String? = null) : OptionKey("OPT", description) {
        override val index: Int = 0
    }

    class OptField(override val index: Int, description: String? = null) : OptionKey("OPT", description) {
        override val code: String? = null
    }

    class NewOpt(override val code: String, description: String? = null) : OptionKey("NEWOPT", description) {
        override val index: Int? = null
    }

    final override fun equals(other: Any?): Boolean =
        other is OptionKey && source == other.source && index == other.index && code == other.code

    final override fun hashCode(): Int = 31 * (31 * source.hashCode() + index.hashCode()) + code.hashCode()

    final override fun toString(): String = listOfNotNull(source, index, code).joinToString(":")

    companion object {
        val VariableSpindleRPM = OptFlag("V", "Spindle supports variable RPM")
        val LineNumbers = OptFlag("N", "Firmware supports line numbers")
        val MistCoolant = OptFlag("M", "Controller supports mist coolant")
        val SingleAxisHoming = OptFlag("H", "Single-axis homing commands are enabled")
        val SoftwareDebounce = OptFlag("S", "Driver supports software debounce")
        val StartupHomingLockDisabled = OptFlag("L", "Startup homing lock is disabled")

        val PlannerBufferSize = OptField(1, "Planner buffer capacity in motion blocks")
        val RxBufferSize = OptField(2, "Receive buffer capacity in bytes")
        val AxisCount = OptField(3, "Number of axes")
        val ToolCount = OptField(4, "Number of tool table entries")

        val EnumerationCommands = NewOpt("ENUMS", "Firmware supports enumerating settings, alarms and errors")
        val LegacyRealtimeCommandsEnabled = NewOpt("RT+", "Legacy realtime commands are enabled")
        val HomingEnabled = NewOpt("HOME", "Homing is enabled")
        val EmergencyStopInput = NewOpt("ES", "Controller reports emergency stop input support")
        val GCodeExpressions = NewOpt("EXPR", "Firmware supports G-code expressions")
        val AutomaticToolChanger = NewOpt("ATC", "Firmware supports an automatic tool changer")
        val SettingDescriptions = NewOpt("SED", "Firmware can report setting descriptions")
        val Ethernet = NewOpt("ETH", "Controller reports an Ethernet interface")
        val SDCard = NewOpt("SD", "Firmware supports SD card storage")
        val FileSystem = NewOpt("FS", "Firmware supports virtual filesystem storage")
        val YModem = NewOpt("YM", "Firmware supports YMODEM file transfer")

        private val flagsByCode = listOf(
            VariableSpindleRPM,
            LineNumbers,
            MistCoolant,
            SingleAxisHoming,
            SoftwareDebounce,
            StartupHomingLockDisabled,
        ).associateBy(OptFlag::code)

        private val newOptionsByCode = listOf(
            EnumerationCommands,
            LegacyRealtimeCommandsEnabled,
            HomingEnabled,
            EmergencyStopInput,
            GCodeExpressions,
            AutomaticToolChanger,
            SettingDescriptions,
            Ethernet,
            SDCard,
            FileSystem,
            YModem,
        ).associateBy(NewOpt::code)

        internal fun flag(code: String): OptFlag = flagsByCode[code] ?: OptFlag(code)

        internal fun newOpt(code: String): NewOpt = newOptionsByCode[code] ?: NewOpt(code)
    }
}
