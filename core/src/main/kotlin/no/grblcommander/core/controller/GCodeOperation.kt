package no.grblcommander.core.controller

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import no.grblcommander.core.commands.Command
import no.grblcommander.core.commands.CommandBuffer
import no.grblcommander.core.commands.CommandResult
import no.grblcommander.core.commands.CommandSource
import no.grblcommander.machine.protocol.ControllerStateType
import no.grblcommander.machine.session.MachineSession
import no.grblcommander.machine.session.MachineSnapshot
import no.grblcommander.machine.session.ManualToolChange
import java.time.Instant

class GCodeOperation internal constructor(
    lines: List<String>,
    val source: CommandSource,
    internal val bufferCapacity: Int,
    private val now: () -> Instant,
) : Operation() {
    constructor(
        lines: List<String>,
        source: CommandSource,
        now: () -> Instant = Instant::now,
    ) : this(lines, source, CommandBuffer.DEFAULT_CAPACITY, now)

    internal constructor(lines: List<String>, source: CommandSource, bufferCapacity: Int) :
        this(lines, source, bufferCapacity, Instant::now)

    init { require(bufferCapacity in 1 until Int.MAX_VALUE) }

    private val program = LineProgram(lines)
    val lines get() = program.source

    enum class Phase { READY, RUNNING, COMPLETED, FAILED, INTERRUPTED }
    data class Progress(
        val phase: Phase = Phase.READY,
        val enqueued: Int? = null,
        val sent: Int? = null,
        val acknowledged: Int? = null,
        val uncertainWrite: Int? = null,
        val executing: Int? = null,
        val executingLineChangedAt: Instant? = null,
        val failedLine: Int? = null,
        val error: String? = null,
        val dispatchPaused: Boolean = false,
        val toolChange: ManualToolChange? = null,
    )

    private val state = MutableStateFlow(Progress())
    val progress = state.asStateFlow()
    /** Only a directly acknowledged, literal T/M6 block identifies the requested tool. */
    fun requestedTool(): String? {
        val row = progress.value.acknowledged ?: return null
        val match = toolBlock.matchEntire(lines[row - 1].trim()) ?: return null
        val number = match.groupValues[1]
        val comment = match.groupValues[2].trim()
        return if (comment.isEmpty()) "T$number" else "T$number — $comment"
    }

    private val gate = Any()
    private var observedSequence = -1L
    private var lastAckSequence = Long.MAX_VALUE
    private var finalAckSequence = Long.MAX_VALUE
    private var currentBuffer: CommandBuffer? = null
    private var heldAfter: Long? = null
    private var holdRequest = 0L
    private var resumeAfter: Long? = null

    override fun requestHold(sequence: Long) = synchronized(gate) {
        holdRequest++
        heldAfter = sequence
        resumeAfter = null
        currentBuffer?.hold()
        state.update { it.copy(dispatchPaused = it.phase == Phase.RUNNING) }
    }

    override fun prepareCycleStart(snapshot: MachineSnapshot): (Long) -> Unit = synchronized(gate) {
        check(snapshot.toolChange != null || snapshot.inState(ControllerStateType.HOLD) ||
            heldAfter?.let { snapshot.reportSequence > it } == true) {
            "Cycle Start requires Hold:0 or an Idle report newer than the requested Hold"
        }
        val request = holdRequest
        return@synchronized { sequence ->
            synchronized(gate) {
                if (heldAfter != null && request == holdRequest) resumeAfter = sequence
            }
        }
    }

    override val needsFreshReportAfterRetirement get() = progress.value.phase != Phase.COMPLETED

    override fun canStart(snapshot: MachineSnapshot) =
        snapshot.usable() && snapshot.inState(ControllerStateType.IDLE)

    override suspend fun execute(scope: CoroutineScope, session: MachineSession, epoch: Long) {
        CommandBuffer(session, bufferCapacity, epoch).use { buffer ->
            buffer.bindReport { command, outcome, snapshot -> record(command, outcome, snapshot, epoch) }
            synchronized(gate) {
                currentBuffer = buffer
                if (heldAfter != null) buffer.hold()
                buffer.start(scope)
            }
            val observations = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                session.state.collect { snapshot ->
                    val usable = synchronized(gate) {
                        session.normalCommandEpoch == epoch && observeSnapshot(snapshot, epoch)
                    }
                    if (!usable) {
                        buffer.invalidate()
                        state.update {
                            if (it.phase in terminal) it else it.copy(
                                phase = Phase.INTERRUPTED, dispatchPaused = false,
                                error = "Controller session or command correlation lost",
                            )
                        }
                    }
                }
            }
            try {
                for (i in lines.indices) {
                    buffer.awaitDispatchEligibility()
                    buffer.enqueue(Command(source, i + 1, program.wire(i)))
                    state.update { it.copy(enqueued = i + 1) }
                }

                buffer.finishProduction()
                buffer.awaitClosed()
                progress.first { it.phase in terminal }
            } catch (closed: CancellationException) {
                currentCoroutineContext().ensureActive()
                buffer.awaitClosed()
            } finally {
                observations.cancel()
            }
        }
    }

    override fun started() {
        state.value = Progress(Phase.RUNNING)
    }

    override fun retired(cause: Throwable?) {
        synchronized(gate) {
            currentBuffer = null
            state.update {
                if (it.phase in terminal) it.copy(executing = null, executingLineChangedAt = null, dispatchPaused = false)
                else it.copy(
                    phase = Phase.INTERRUPTED,
                    executing = null, executingLineChangedAt = null,
                    dispatchPaused = false,
                    error = interruptionReason ?: cause?.message ?: "Execution ended",
                )
            }
        }
    }

    private fun record(
        command: Command,
        outcome: CommandResult,
        snapshot: MachineSnapshot,
        epoch: Long,
    ) {
        synchronized(gate) {
            val line = checkNotNull(command.line) { "Operation command must have a source line" }
            val sequence = snapshot.reportSequence
            if (outcome is CommandResult.Reply && outcome.acknowledgment.accepted) {
                lastAckSequence = outcome.acknowledgment.reportSequence ?: sequence
                if (line == lines.size) finalAckSequence = lastAckSequence
            }
            state.update {
                when (outcome) {
                    CommandResult.Sent -> it.copy(sent = line)
                    CommandResult.UncertainWrite -> it.copy(uncertainWrite = line)
                    is CommandResult.Interrupted -> it.copy(
                        phase = Phase.INTERRUPTED, dispatchPaused = false, failedLine = line, error = interruptionReason ?: outcome.cause.message,
                    )
                    is CommandResult.Reply -> when {
                        !outcome.acknowledgment.accepted -> it.copy(
                            phase = Phase.FAILED, dispatchPaused = false, failedLine = line, error = "error:${outcome.acknowledgment.errorCode}",
                        )
                        else -> it.copy(acknowledged = line)
                    }
                }
            }
            observeSnapshot(snapshot, epoch)
        }
    }

    private fun observeSnapshot(snapshot: MachineSnapshot, epoch: Long): Boolean {
        if (interruptionReason != null) return true
        if (snapshot.commandEpoch != epoch || !snapshot.usable()) return false

        val sequence = snapshot.reportSequence

        if (!snapshot.isFresh(now)) {
            return true
        }

        val newObservation = sequence > observedSequence
        if (newObservation) observedSequence = sequence
        if (resumeAfter?.let { sequence > it } == true && snapshot.inState(ControllerStateType.RUN, ControllerStateType.IDLE)){
            heldAfter = null
            resumeAfter = null
            currentBuffer?.resume()
        }

        state.update {
            val executing = program.lineNumbers[snapshot.status?.executingLineNumber]?.takeIf { line ->
                val acknowledged = it.acknowledged ?: 0
                newObservation && (snapshot.inState(ControllerStateType.RUN, ControllerStateType.HOLD)) &&
                    (line < acknowledged || (line == acknowledged && sequence > lastAckSequence)) &&
                    line > (it.executing ?: -1)
            } ?: it.executing

            val phase = if (it.phase == Phase.RUNNING
                && snapshot.inState(ControllerStateType.IDLE)
                && sequence > finalAckSequence
            ) Phase.COMPLETED else it.phase
            it.copy(
                phase = phase,
                dispatchPaused = phase == Phase.RUNNING && heldAfter != null,
                toolChange = snapshot.toolChange.takeIf { phase == Phase.RUNNING },
                executing = executing.takeUnless { phase == Phase.COMPLETED },
                executingLineChangedAt = when {
                    phase == Phase.COMPLETED -> null
                    executing != it.executing -> snapshot.executingLineChangedAt
                    else -> it.executingLineChangedAt
                },
            )
        }
        return true
    }

    private companion object {
        val toolBlock = Regex("""(?:N[0-9]+\s*)?T([0-9]+)\s*M0?6\s*(?:;(.*))?""", RegexOption.IGNORE_CASE)
        val terminal = setOf(Phase.COMPLETED, Phase.INTERRUPTED, Phase.FAILED)
    }
}
