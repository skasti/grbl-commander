package no.grblcommander.machine.session

import java.io.Closeable
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import no.grblcommander.machine.firmware.FirmwareInfo
import no.grblcommander.machine.protocol.ControllerStatus
import no.grblcommander.machine.settings.MachineSettings
import no.grblcommander.machine.transport.TransportLease

/** Application integration boundary, owned above the UI mode/screen lifetime. */
interface MachineSession : Closeable {
    val state: StateFlow<MachineSnapshot>

    /** Current snapshot of observed firmware information. Reading it does not issue commands. */
    val firmwareInfo: FirmwareInfo
    /** Last settings reported on this connection. Reading the snapshot never queries the controller. */
    val machineSettings: MachineSettings
    /** Passive, bounded, non-blocking multicast. Replays a bounded recent buffer. */
    val communication: Flow<CommunicationEvent>
    /** Snapshot of the bounded recent replay tail, including events not yet handled by a collector. */
    val recentCommunication: List<CommunicationEvent>
    /** Events evicted before handoff to at least one subscriber, counted once per event; not byte loss. */
    val droppedCommunicationEvents: StateFlow<Long>
    /** Connect and await a controller status report; never reset or unlock implicitly. */
    suspend fun connect()
    /**
     * One line; acknowledgment is not execution completion. A non-critical interrupted
     * line can drain its own late ok/error; critical events require explicit reset.
     * Neither blocks status access. Interrupted queued lines are never replayed.
     */
    suspend fun executeLine(command: String): CommandAcknowledgment
    /** A session-local fence invalidated by a reset, alarm or uncertain response. */
    val normalCommandEpoch: Long get() = state.value.commandEpoch
    /**
     * Submit a line only while the caller's correlation fence holds. Invoke [onSent] once
     * after a successful full write and before awaiting its response. Invoke [onUncertainWrite]
     * instead if the write fails and some or all bytes may have reached the controller.
     * Admission failure and known local rejection invoke neither callback.
     */
    suspend fun executeLine(
        command: String,
        expectedEpoch: Long,
        onUncertainWrite: () -> Unit = {},
        onSent: () -> Unit = {},
    ): CommandAcknowledgment
    /**
     * Bypasses normal-command admission and acknowledgment waits, including during
     * alarm/uncertain normal-command outcomes. Outcomes are reported without replay;
     * a usable transport remains connected. A successfully or uncertainly transmitted
     * soft reset uses reset() to establish a fresh response boundary on the same transport.
     */
    suspend fun sendRealtime(command: RealtimeCommand): RealtimeOutcome
    /** Submit one bounded jog. Acceptance does not mean that motion completed. */
    suspend fun jog(request: JogRequest, expectedEpoch: Long = normalCommandEpoch): CommandAcknowledgment =
        throw UnsupportedOperationException("Jog is unavailable for this session")

    /** Cancel without waiting for a line acknowledgment. [confirmationTimeout] covers status confirmation after the write. */
    suspend fun jogCancel(
        expectedEpoch: Long = normalCommandEpoch,
        confirmationTimeout: Duration = 600.milliseconds,
    ): RealtimeOutcome =
        RealtimeOutcome.Unavailable("Jog Cancel is unavailable for this session")

    /** Request Feed Hold and report the transport write outcome. */
    suspend fun feedHold(): RealtimeOutcome = RealtimeOutcome.Unavailable("Feed Hold is unavailable for this session")

    /**
     * Validate the latest status at the session writer before sending Cycle Start.
     * Success includes the report sequence observed after the write.
     */
    suspend fun cycleStart(): RealtimeOutcome =
        RealtimeOutcome.Unavailable("Cycle Start is unavailable for this session")
    /**
     * Explicitly reset once and await an initialization banner plus a fresh status report
     * on the same transport. Never replay old lines, unlock or home automatically.
     * Success includes the command epoch at the verified reset boundary.
     */
    suspend fun reset(): RealtimeOutcome
    /**
     * Coordinate firmware Stop. [reserve] checks caller ownership and invokes
     * the supplied barrier installation in the same synchronous critical section.
     */
    suspend fun stop(reserve: (() -> Unit) -> Unit = { it() }): RealtimeOutcome =
        RealtimeOutcome.Unavailable("Firmware Stop is unavailable for this session")
    /** Request and await a subsequent controller report, independently of normal commands. */
    suspend fun queryStatus(): ControllerStatus
    /**
     * Borrow the connected byte stream if the synchronized session has a fresh Idle observation
     * at handover. [acquisitionTimeout] bounds waiting for command and I/O access.
     * The timeout defaults to one second and must be finite and positive. Closing runs
     * optional [cleanup] once with exclusive access to the lease after started I/O settles.
     * The caller owns protocol
     * cleanup, including its timeout and error handling.
     */
    suspend fun acquireTransportLease(
        acquisitionTimeout: Duration = 1.seconds,
        cleanup: (suspend (TransportLease) -> Unit)? = null,
    ): TransportLease = throw UnsupportedOperationException("Transport leasing is unavailable for this session")

    /** Close is idempotent; wait for owned coroutines after closing when disposing a service. */
    suspend fun awaitClosed()
}
