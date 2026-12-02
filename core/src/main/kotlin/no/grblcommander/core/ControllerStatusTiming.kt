package no.grblcommander.core

import java.time.Duration
import kotlin.time.Duration.Companion.milliseconds

internal val STATUS_POLL_INTERVAL = 500.milliseconds
internal val STATUS_MAX_AGE = Duration.ofSeconds(3)
