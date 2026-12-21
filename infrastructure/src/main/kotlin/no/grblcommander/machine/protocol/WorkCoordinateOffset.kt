package no.grblcommander.machine.protocol

/** Stored offset for one work coordinate system, in reported axis order. */
data class WorkCoordinateOffset(
    val system: WorkCoordinateSystem,
    val offsets: List<Double>,
) {
    val name: String get() = system.code

    companion object {
        internal fun parse(line: String): WorkCoordinateOffset? {
            if (!line.startsWith("[G5") || !line.endsWith(']')) return null
            val system = WorkCoordinateSystem.fromCode(line.substringBefore(':').drop(1)) ?: return null
            val data = line.substringAfter(':').dropLast(1)
            // Builds with rotation enabled append the angle after the axis values.
            if (':' in data && data.substringAfter(':').toDoubleOrNull()?.isFinite() != true) return null
            val offsets = GrblProtocol.parsePosition(data.substringBefore(':')) ?: return null
            return WorkCoordinateOffset(system, offsets)
        }
    }
}
