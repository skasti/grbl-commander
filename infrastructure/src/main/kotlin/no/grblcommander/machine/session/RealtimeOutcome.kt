package no.grblcommander.machine.session

import java.io.IOException
import no.grblcommander.machine.protocol.ControllerStatus

sealed interface RealtimeOutcome {
    /** The command is known to be unsent. */
    data class Unavailable(val reason: String, internal val cause: Exception? = null) : RealtimeOutcome

    /** The write outcome or expected firmware response could not be established. */
    data class Unconfirmed(val reason: String, internal val cause: Exception? = null) : RealtimeOutcome

    /** Session observation at the command's completion point. */
    data class Success(val status: ControllerStatus?, val reportSequence: Long, val epoch: Long) : RealtimeOutcome

    fun getOrThrow(): Success = when (this) {
        is Success -> this
        is Unavailable -> throw cause ?: IOException(reason)
        is Unconfirmed -> throw cause ?: IOException(reason)
    }
}
