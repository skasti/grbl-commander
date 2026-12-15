package no.grblcommander.core.controller

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import no.grblcommander.core.commands.CommandBuffer
import no.grblcommander.machine.protocol.ControllerStateType
import no.grblcommander.machine.session.MachineSession
import no.grblcommander.machine.session.MachineSnapshot

/** A sequential machine procedure with a retained result and its own execution scope. */
class WorkflowOperation<T> internal constructor(
    private val admission: (MachineSnapshot) -> Boolean = ::manualReady,
    private val allowsCycleStart: Boolean = true,
    override val needsFreshReportAfterRetirement: Boolean = true,
    private val work: suspend CoroutineScope.(MachineSession, Long, (T) -> Unit) -> T,
) : Operation() {
    private val result = CompletableDeferred<T>()
    private val latest = MutableStateFlow<T?>(null)
    val results = latest.asStateFlow()

    override fun canStart(snapshot: MachineSnapshot) = admission(snapshot)

    override fun prepareCycleStart(snapshot: MachineSnapshot): (Long) -> Unit {
        if (snapshot.inState(ControllerStateType.TOOL)) return {}
        check(allowsCycleStart) { "Cycle Start is unavailable during this operation" }
        return super.prepareCycleStart(snapshot)
    }

    override suspend fun execute(scope: CoroutineScope, session: MachineSession, epoch: Long) {
        try {
            val completed = work(scope, session, epoch) { latest.value = it }
            latest.value = completed
            result.complete(completed)
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            result.completeExceptionally(failure)
        }
    }

    override fun retired(cause: Throwable?) {
        if (cause != null) result.completeExceptionally(cause)
    }

    suspend fun awaitResult(): T {
        awaitFinished()
        return result.await()
    }
}

internal suspend fun <T> CoroutineScope.withCommands(
    session: MachineSession,
    epoch: Long,
    work: suspend CommandBuffer.() -> T,
): T = CommandBuffer(session, capacity = 1, epoch = epoch, continueAfterRejection = true).use { buffer ->
    buffer.start(this)
    buffer.work()
}

internal fun manualReady(snapshot: MachineSnapshot) = snapshot.protocolReady() &&
    snapshot.inState(ControllerStateType.IDLE, ControllerStateType.ALARM, ControllerStateType.CHECK)
