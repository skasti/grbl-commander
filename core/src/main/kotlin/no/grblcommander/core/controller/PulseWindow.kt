package no.grblcommander.core.controller

import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** Arrival times for one direction and one set of jog settings. No queued motion. */
internal class PulseWindow {
    private val arrivals = ArrayDeque<Duration>()
    val lastPulse: Duration get() = arrivals.last()

    fun clear() = arrivals.clear()

    fun record(now: Duration, interval: Duration): Boolean {
        while (arrivals.isNotEmpty() && now - arrivals.first() > 1.seconds) arrivals.removeFirst()
        arrivals.addLast(now)
        return arrivals.size > 1 && now - arrivals.first() <= interval * (arrivals.size - 1)
    }

    companion object {
        fun interval(stepLength: Float, feedRate: Float) = (60.0 * stepLength / feedRate).seconds

        fun timeout(interval: Duration) = (interval * 2).coerceIn(50.milliseconds, 200.milliseconds)
    }
}
