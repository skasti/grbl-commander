package no.grblcommander.machine.session

import java.math.BigDecimal

/** One relative linear displacement, not a continuous-motion policy. */
data class JogRequest(
    val axis: Axis,
    val distanceMm: Double,
    val feedMmPerMinute: Double,
) {
    enum class Axis { X, Y, Z }

    init {
        require(distanceMm.isFinite() && distanceMm.toFloat().isFinite() && distanceMm.toFloat() != 0f)
        require(feedMmPerMinute.isFinite() && feedMmPerMinute.toFloat().isFinite() && feedMmPerMinute.toFloat() > 0f)
    }

    internal fun command(): String =
        $$"$J=G91 G21 $${axis.name}$${decimal(distanceMm)} F$${decimal(feedMmPerMinute)}"

    private fun decimal(value: Double) = BigDecimal.valueOf(value).stripTrailingZeros().toPlainString()
}
