package no.grblcommander.machine.session

import java.math.BigDecimal

/** One relative displacement, not a continuous-motion policy. */
data class JogRequest(
    val axis: Axis,
    val distance: Double,
    val feedRate: Double,
) {
    enum class Axis { X, Y, Z }

    // Compatibility for core callers until they use the unit-neutral fields.
    val distanceMm get() = distance
    val feedMmPerMinute get() = feedRate
    fun copy(distanceMm: Double) = JogRequest(axis, distanceMm, feedRate)

    init {
        require(distance.isFinite() && distance.toFloat().isFinite() && distance.toFloat() != 0f)
        require(feedRate.isFinite() && feedRate.toFloat().isFinite() && feedRate.toFloat() > 0f)
    }

    internal fun command(): String =
        $$"$J=G91 $${axis.name}$${decimal(distance)} F$${decimal(feedRate)}"

    private fun decimal(value: Double) = BigDecimal.valueOf(value).stripTrailingZeros().toPlainString()
}
