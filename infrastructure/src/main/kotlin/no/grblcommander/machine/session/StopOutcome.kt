package no.grblcommander.machine.session

import no.grblcommander.machine.protocol.ControllerStatus

sealed interface StopOutcome {
    data class Unavailable(val reason: String) : StopOutcome
    data class Unconfirmed(val reason: String) : StopOutcome
    /** The firmware emitted Stop feedback and then reported this actual controller state. */
    data class FirmwareReported(val status: ControllerStatus) : StopOutcome
}
