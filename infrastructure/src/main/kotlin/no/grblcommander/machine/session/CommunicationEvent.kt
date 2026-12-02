package no.grblcommander.machine.session

import java.time.Instant

/** Diagnostic observation, never an execution/delivery receipt. Sequence is session-local. */
data class CommunicationEvent(
    val sequence: Long,
    val timestamp: Instant,
    val direction: Direction,
    val category: Category,
    /** Decoded RX, exact TX including LF, or a local diagnostic. Realtime is visible ASCII/hex. */
    val text: String,
    val outcome: Outcome,
    /** Transport failure observations refer to the preceding transport handoff attempt. */
    val attemptSequence: Long? = null,
    val detail: String? = null,
) {
    enum class Direction { TX, RX, LOCAL }
    enum class Category { COMMAND, REALTIME, STATUS, ACKNOWLEDGMENT, ERROR, ALARM, STARTUP, INFORMATION }
    enum class Outcome { RECEIVED, ATTEMPTED, LOCAL_REJECTION, UNCERTAIN, REPORTED }
}
