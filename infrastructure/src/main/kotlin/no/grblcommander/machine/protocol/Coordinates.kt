package no.grblcommander.machine.protocol

import no.grblcommander.machine.firmware.ReportedAxis

/** One report in wire order, with the axis labels known to its session. */
data class Coordinates(
    internal val values: List<Double> = emptyList(),
    internal val labels: List<String> = emptyList(),
) {
    val size get() = values.size
    fun isEmpty() = values.isEmpty()

    // Temporary positional access for downstream callers during migration.
    fun getOrNull(index: Int) = values.getOrNull(index)
    fun first() = values.first()
    fun drop(count: Int) = values.drop(count)

    operator fun get(axis: Axis): Double? = values.getOrNull(labels.indexOf(axis.name))

    /** Presentation may also read unknown labels, but only at their observed slot. */
    operator fun get(slot: ReportedAxis): Double? =
        if (labels.getOrNull(slot.index) == slot.label) values.getOrNull(slot.index) else null

    internal fun withLabels(axes: List<String>) =
        if (isEmpty() || axes == labels) this else Coordinates(values, axes)
}
