package no.grblcommander.machine.protocol

/** Stored offsets reported by $#, independent of the effective realtime WCO. */
@ConsistentCopyVisibility
data class WorkCoordinateOffsets internal constructor(
    private val entries: Map<WorkCoordinateSystem, Coordinates> = emptyMap(),
) {
    operator fun get(system: WorkCoordinateSystem): Coordinates = entries[system] ?: Coordinates()

    internal fun updated(offset: WorkCoordinateOffset, axes: List<String>) =
        WorkCoordinateOffsets(entries + (offset.system to Coordinates(offset.offsets, axes)))

    internal fun withLabels(axes: List<String>) =
        WorkCoordinateOffsets(entries.mapValues { it.value.withLabels(axes) })
}

internal data class WorkCoordinateOffset(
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
