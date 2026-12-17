package no.grblcommander.core.controller

import no.grblcommander.machine.session.RealtimeOutcome

class ControllerActionException(
    val reason: Reason,
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause) {
    enum class Reason { NOT_SENT, REJECTED, UNCONFIRMED }

    companion object {
        fun from(outcome: RealtimeOutcome): ControllerActionException? = when (outcome) {
            is RealtimeOutcome.Success -> null
            is RealtimeOutcome.Unavailable -> ControllerActionException(Reason.NOT_SENT, outcome.reason, outcome.cause)
            is RealtimeOutcome.Unconfirmed -> ControllerActionException(Reason.UNCONFIRMED, outcome.reason, outcome.cause)
        }
    }
}
