package no.grblcommander.core.controller

import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import no.grblcommander.machine.protocol.ControllerState
import no.grblcommander.machine.protocol.ControllerStateType
import no.grblcommander.machine.session.MachineSession
import no.grblcommander.machine.session.MachineSnapshot

/** A single-use reservation of the Controller's ordinary command stream. */
abstract class Operation internal constructor() {
    private val finished = CompletableDeferred<Unit>()
    @Volatile private var execution: Job? = null
    private val interruption = AtomicReference<String?>()
    internal val interruptionReason: String? get() = interruption.get()

    internal abstract fun canStart(snapshot: MachineSnapshot): Boolean
    internal abstract val needsFreshReportAfterRetirement: Boolean
    internal open fun requestHold(sequence: Long) {}

    /** Validate Cycle Start for this operation and return its reaction to a successful write. */
    internal open fun prepareCycleStart(snapshot: MachineSnapshot): (Long) -> Unit {
        check(snapshot.inState(ControllerStateType.HOLD)) { "Active operation does not permit Cycle Start from Idle" }
        return {}
    }
    internal open fun started() {}
    internal open fun retired(cause: Throwable?) {}
    internal abstract suspend fun execute(scope: CoroutineScope, session: MachineSession, epoch: Long)

    @Synchronized
    internal fun prepare(parent: CoroutineScope, session: MachineSession, epoch: Long) {
        check(execution == null) { "Operation already accepted" }
        execution = parent.launch(start = CoroutineStart.LAZY) { execute(this, session, epoch) }
    }

    internal fun start(onFinished: (Operation) -> Unit) {
        val job = checkNotNull(execution)
        started()
        job.invokeOnCompletion { cause ->
            try {
                retired(cause)
            } finally {
                try {
                    onFinished(this)
                } finally {
                    finished.complete(Unit)
                }
            }
        }
        job.start()
    }

    internal fun interrupt(reason: String) {
        interruption.compareAndSet(null, reason)
        execution?.cancel(CancellationException(reason))
    }

    internal suspend fun awaitFinished() = finished.await()
}
