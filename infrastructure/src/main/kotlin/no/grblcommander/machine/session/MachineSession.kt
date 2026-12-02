package no.grblcommander.machine.session

import java.io.Closeable
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.Flow
import no.grblcommander.machine.protocol.ControllerStateType
import no.grblcommander.machine.protocol.ControllerStatus

/** Application integration boundary, owned above the UI mode/screen lifetime. */
interface MachineSession : Closeable {
    val state: StateFlow<MachineSnapshot>
    /** Passive, bounded, non-blocking multicast. Replays a bounded recent buffer. */
    val communication: Flow<CommunicationEvent>
    /** Snapshot of the bounded recent replay tail, including events not yet handled by a collector. */
    val recentCommunication: List<CommunicationEvent>
    /** Events evicted before handoff to at least one subscriber, counted once per event; not byte loss. */
    val droppedCommunicationEvents: StateFlow<Long>
    /** Publish a local diagnostic through the session's communication stream. */
    fun reportDiagnostic(message: String, failure: Boolean = false) {}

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
     * As above, with a final dispatch check. The production session checks this
     * while holding its writer, before any line bytes are handed off.
     */
    suspend fun executeLine(
        command: String,
        expectedEpoch: Long,
        onUncertainWrite: () -> Unit,
        onSent: () -> Unit,
        permitWrite: () -> Boolean,
    ): CommandAcknowledgment {
        if (!permitWrite()) throw CommandDispatchPausedException()
        return executeLine(command, expectedEpoch, onUncertainWrite, onSent)
    }
    /**
     * Bypasses normal-command admission and acknowledgment waits, including during
     * alarm/uncertain normal-command outcomes. Exceptions propagate without replay;
     * a usable transport remains connected. A successfully or uncertainly transmitted
     * soft reset uses reset() to establish a fresh response boundary on the same transport.
     */
    suspend fun sendRealtime(command: RealtimeCommand)
    /** Apply an application admission check immediately before a realtime write. */
    suspend fun sendRealtime(command: RealtimeCommand, checkAdmission: () -> Unit) {
        checkAdmission()
        sendRealtime(command)
    }
    /** Validate Cycle Start at the shared writer before sending the realtime byte. */
    suspend fun cycleStart(
        requireHold: Boolean,
        isFresh: (MachineSnapshot) -> Boolean,
        checkApplication: (MachineSnapshot) -> Unit,
        onWritten: (Long) -> Unit,
    ) {
        sendRealtime(RealtimeCommand.CYCLE_START) {
            val snapshot = state.value
            val controllerState = snapshot.status?.state
            val holdComplete = controllerState?.type == ControllerStateType.HOLD && controllerState.code == 0
            val idleAllowed = !requireHold && controllerState?.type == ControllerStateType.IDLE
            check(snapshot.normalCommandsSynchronized && !snapshot.resetInProgress && !snapshot.resetRequired &&
                snapshot.alarmCode == null && isFresh(snapshot) && (holdComplete || idleAllowed)) {
                "Cycle Start requires eligible fresh Idle or Hold:0"
            }
            checkApplication(snapshot)
        }
        onWritten(state.value.reportSequence)
    }
    /**
     * Explicitly reset once and await an initialization banner plus a fresh status report
     * on the same transport. Never replay old lines, unlock or home automatically.
     * A remaining alarm/resetRequired flag must still be handled by the application.
     */
    suspend fun reset()
    /** Return the command epoch established at the successful reset boundary. */
    suspend fun resetAndGetEpoch(): Long {
        reset()
        return normalCommandEpoch
    }
    /**
     * Coordinate firmware Stop. [reserve] checks caller ownership and invokes
     * the supplied barrier installation in the same synchronous critical section.
     */
    suspend fun stop(reserve: (() -> Unit) -> Unit = { it() }): StopOutcome = StopOutcome.Unavailable("Firmware Stop is unavailable for this session")
    /** Request and await a subsequent controller report, independently of normal commands. */
    suspend fun queryStatus(): ControllerStatus
    /**
     * Prepare a lazy task owned by this session. The caller starts it after the handshake.
     * Closing the session cancels the task, and awaitClosed waits for its cleanup.
     */
    fun prepareSessionTask(block: suspend () -> Unit): Job
    /** Close is idempotent; wait for owned coroutines after closing when disposing a service. */
    suspend fun awaitClosed()
}

