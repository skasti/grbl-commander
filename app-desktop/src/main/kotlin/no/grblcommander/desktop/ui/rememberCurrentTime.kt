package no.grblcommander.desktop.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import java.time.Instant
import kotlinx.coroutines.delay
import kotlin.time.Duration.Companion.seconds

private val CURRENT_TIME_REFRESH_INTERVAL = 1.seconds

/** Freshness must update even when no controller reports arrive. */
@Composable
internal fun rememberCurrentTime(): Instant {
    val now by produceState(Instant.now()) {
        while (true) { delay(CURRENT_TIME_REFRESH_INTERVAL); value = Instant.now() }
    }
    return now
}
