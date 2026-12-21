package no.grblcommander.machine.session

import no.grblcommander.machine.protocol.ControllerAlarm
import no.grblcommander.machine.protocol.ControllerState
import no.grblcommander.machine.protocol.ControllerStateType
import no.grblcommander.machine.protocol.ControllerStatus
import no.grblcommander.machine.protocol.GCodeParserState
import no.grblcommander.machine.protocol.WorkCoordinateOffset
import java.time.Duration
import java.time.Instant

internal val STATUS_MAX_AGE = Duration.ofSeconds(3)

data class MachineSnapshot(
    val connection: Connection = Connection.DISCONNECTED,
    /** Last observation. Check [connection] and [isFresh] before treating it as live. */
    val status: ControllerStatus? = null,
    val reportedAt: Instant? = null,
    val reportSequence: Long = 0,
    val lastMessage: String? = null,
    val failure: String? = null,
    /** Latest ALARM/status code; reset invalidates it, and non-Alarm reports clear it. */
    val alarmCode: Int? = null,
    val alarmDescription: String? = null,
    /** Protocol restriction, independent of transport health and the visible alarm. */
    val resetRequired: Boolean = false,
    val resetInProgress: Boolean = false,
    /** False while a line response, reset boundary or critical event remains unresolved. */
    val normalCommandsSynchronized: Boolean = true,
    /** Local write/query diagnostic, separate from controller messages and fatal failure. */
    val lastRealtimeFailure: String? = null,
    /** Ordinary command generation associated with this published state. */
    val commandEpoch: Long = 0,
    val executingLineChangedAt: Instant? = null,
    val parserState: GCodeParserState = GCodeParserState(),
    /** Last reported offsets per system, separate from the effective WCO in status. */
    val wco: List<WorkCoordinateOffset> = emptyList(),
) {
    val alarm: ControllerAlarm? get() = alarmCode?.let { ControllerAlarm.fromCode(it, alarmDescription) }

    enum class Connection { DISCONNECTED, CONNECTING, CONNECTED, FAILED, CLOSED }

    internal fun withWorkCoordinateOffset(offset: WorkCoordinateOffset): MachineSnapshot {
        val index = wco.indexOfFirst { it.system == offset.system }
        return copy(wco = buildList {
            addAll(wco)
            if (index < 0) add(offset) else set(index, offset)
        })
    }

    /** Checks whether [reportedAt] is within the last three seconds, including both endpoints. */
    fun isFresh(now: () -> Instant = { Instant.now() }): Boolean {
        val age = Duration.between(reportedAt ?: return false, now())
        return !age.isNegative && age <= STATUS_MAX_AGE
    }

    fun inState(type: ControllerStateType): Boolean {
        return status?.state?.type == type
    }

    fun inState(vararg types: ControllerStateType): Boolean {
        return status?.state?.type in types
    }

    fun inState(state: ControllerState): Boolean {
        return status?.state == state
    }
}
