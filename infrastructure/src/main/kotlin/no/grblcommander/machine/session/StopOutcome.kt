package no.grblcommander.machine.session

import no.grblcommander.machine.protocol.ControllerStatus

sealed interface StopOutcome {
    data class Unavailable(val reason: String) : StopOutcome
    data class Unconfirmed(val reason: String) : StopOutcome
    /** Stop feedback was confirmed. The subsequent controller state may be unavailable. */
    data class FirmwareReported(val status: ControllerStatus?) : StopOutcome
}
