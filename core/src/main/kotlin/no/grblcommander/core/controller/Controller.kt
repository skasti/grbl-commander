package no.grblcommander.core.controller

import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import no.grblcommander.core.connection.ControllerEndpoint
import no.grblcommander.core.connection.ControllerTraffic
import no.grblcommander.filesystem.Folder
import no.grblcommander.machine.firmware.FirmwareInfo
import no.grblcommander.machine.protocol.ControllerStatus
import no.grblcommander.machine.protocol.WorkCoordinateSystem
import no.grblcommander.machine.session.CommandAcknowledgment
import no.grblcommander.machine.session.MachineSnapshot
import no.grblcommander.machine.session.RealtimeCommand
import no.grblcommander.machine.session.RealtimeOutcome

/** Application boundary for one machine connection and its operations. */
interface Controller {
    enum class ConnectionIntent { MANUAL, STARTUP }
    data class SessionIdentity(val id: Long, val endpoint: ControllerEndpoint)

    val state: StateFlow<MachineSnapshot>
    val firmwareInfo: FirmwareInfo
    val activeOperation: StateFlow<Operation?>
    val selectedEndpoint: StateFlow<ControllerEndpoint?>
    val sessionIdentity: StateFlow<SessionIdentity?>
    fun statusIsFresh(): Boolean

    val jogging: JogHandler
    val home: ControllerAction
    val unlock: ControllerAction
    val changeWCS: ParameterizedControllerAction<WorkCoordinateSystem>
    val feedHold: ControllerAction
    val cycleStart: ControllerAction
    val reset: ControllerAction

    fun run(operation: Operation)
    /** A custom [admission] replaces the default manual command predicate. */
    suspend fun executeLine(
        command: String,
        admission: (MachineSnapshot) -> Boolean = ::manualReady,
    ): CommandAcknowledgment
    suspend fun sendRealtime(command: RealtimeCommand): RealtimeOutcome
    suspend fun queryStatus(): ControllerStatus
    suspend fun stop(operation: Operation? = null): RealtimeOutcome

    val traffic: SharedFlow<ControllerTraffic>
    val trafficCursor: Long
    val droppedCommunicationEvents: StateFlow<Long>
    fun diagnosticSnapshot(): List<ControllerTraffic>

    fun storageRoot(expectedSession: SessionIdentity): Folder?
    suspend fun discoverStorage(): List<Folder>

    suspend fun connect(
        endpoint: ControllerEndpoint,
        intent: ConnectionIntent = ConnectionIntent.MANUAL,
        resetConfirmed: Boolean = false,
    )
    fun suppressStartupConnection()
    suspend fun disconnect()
    suspend fun reconfigure(endpoint: ControllerEndpoint)
    suspend fun close()
}
