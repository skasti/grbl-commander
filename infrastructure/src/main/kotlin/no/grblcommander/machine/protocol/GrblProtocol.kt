package no.grblcommander.machine.protocol

import java.util.Collections

object GrblProtocol {
    /** Maximum printable ASCII bytes in an ordinary command before its line feed. */
    const val MAX_COMMAND_LENGTH = 120

    /** Maximum N word used for executing-line correlation. */
    const val MAX_LINE_NUMBER = 10_000_000

    fun parse(line: String): GrblMessage {
        if (line == "ok") return GrblMessage.Ok
        if (line.startsWith("error:")) line.substringAfter(':').toIntOrNull()?.let {
            return GrblMessage.Error(it)
        }
        if (line.startsWith("ALARM:")) line.substringAfter(':').toIntOrNull()?.takeIf { it > 0 }?.let {
            return GrblMessage.Alarm(it)
        }
        if (line.startsWith("[ALARMCODE:") && line.endsWith(']')) {
            val parts = line.substring(11, line.length - 1).split('|', limit = 3)
            val code = parts.firstOrNull()?.toIntOrNull()?.takeIf { it > 0 }
            if (code != null && parts.size == 3 && parts[2].isNotBlank()) {
                return GrblMessage.AlarmDescription(code, parts[2])
            }
        }
        if (line.startsWith("Grbl ", ignoreCase = true) || line.startsWith("grblHAL ", ignoreCase = true)) {
            return GrblMessage.Startup(line)
        }
        if (line.startsWith('<') && line.endsWith('>')) {
            parseStatus(line)?.let { return GrblMessage.Status(it) }
        }
        return GrblMessage.Information(line)
    }

    internal fun parsePosition(value: String): List<Double>? {
        val numbers = value.split(',').map { it.toDoubleOrNull()?.takeIf(Double::isFinite) ?: return null }
        return Collections.unmodifiableList(numbers)
    }

    private fun parseStatus(line: String): ControllerStatus? {
        val parts = line.substring(1, line.length - 1).split('|')
        if (parts[0].isBlank()) return null
        val fields = linkedMapOf<String, String>()
        for (part in parts.drop(1)) {
            val separator = part.indexOf(':')
            if (separator <= 0) return null
            val key = part.substring(0, separator)
            if (fields.put(key, part.substring(separator + 1)) != null) return null
        }
        fun position(key: String): List<Double>? = fields[key]?.let(::parsePosition)
        val machine = position("MPos")
        val work = position("WPos")
        val offset = position("WCO")
        if (("MPos" in fields && machine == null) || ("WPos" in fields && work == null)) return null
        return ControllerStatus(
            parts[0], Coordinates(machine.orEmpty()), Coordinates(work.orEmpty()),
            Coordinates(offset.orEmpty()), Collections.unmodifiableMap(fields),
        )
    }

    /** Returns a framing error for a command that cannot be sent as an ordinary GRBL line. */
    fun commandValidationError(command: String): String? = when {
        command.length > MAX_COMMAND_LENGTH -> "Command exceeds conservative GRBL line capacity ($MAX_COMMAND_LENGTH bytes)"
        command.any { it.code !in 32..126 || it in "?!~" } ->
            "Use one ASCII line without embedded real-time commands"
        else -> null
    }

    fun encodeCommand(command: String): ByteArray {
        commandValidationError(command)?.let { throw IllegalArgumentException(it) }
        return (command + "\n").toByteArray(Charsets.US_ASCII)
    }
}
