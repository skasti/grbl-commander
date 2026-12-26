package no.grblcommander.machine.session

import java.math.BigDecimal

/** One relative displacement, not a continuous-motion policy. */
data class JogRequest(
    val axis: Axis,
    val distance: Double,
    val feedRate: Double,
) {
    typealias Axis = no.grblcommander.machine.protocol.Axis

    init {
        require(distance.isFinite() && distance.toFloat().isFinite() && distance.toFloat() != 0f)
        require(feedRate.isFinite() && feedRate.toFloat().isFinite() && feedRate.toFloat() > 0f)
    }

    internal fun command(): String =
        $$"$J=G91 $${axis.name}$${decimal(distance)} F$${decimal(feedRate)}"

    private fun decimal(value: Double) = BigDecimal.valueOf(value).stripTrailingZeros().toPlainString()
}
