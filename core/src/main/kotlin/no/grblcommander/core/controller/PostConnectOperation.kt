package no.grblcommander.core.controller

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import no.grblcommander.machine.session.MachineSession
import no.grblcommander.machine.session.MachineSnapshot

class PostConnectOperation internal constructor(
    internal val resetsController: Boolean,
    private val queries: List<String>,
    startupResetSuppressed: Boolean,
) : ControllerOperation() {
    private val mutableResults = MutableStateFlow(
        if (startupResetSuppressed) listOf("Controller reset skipped: startup has no operator consent.") else emptyList(),
    )
    val results = mutableResults.asStateFlow()

    // The Controller reserves setup during connect, before admitting external work.
    internal override fun canStart(snapshot: MachineSnapshot) = false
    internal override val needsFreshReportAfterRetirement = false
    internal override var recoveryAfterRetirement: Boolean? = null
        private set

    internal override suspend fun execute(scope: CoroutineScope, session: MachineSession, epoch: Long) {
        val queryEpoch = if (resetsController) {
            try {
                val synchronizedEpoch = session.resetAndGetEpoch()
                recoveryAfterRetirement = false
                record("Controller reset synchronized.")
                synchronizedEpoch
            } catch (failure: Exception) {
                currentCoroutineContext().ensureActive()
                recoveryAfterRetirement = true
                record("Controller reset failed: ${failure.message}. Queries skipped.")
                return
            }
        } else epoch

        WorkflowCommands(session, queryEpoch, scope).run {
            for (query in queries) {
                try {
                    val result = send(query)
                    if (result.accepted) record("$query acknowledged.")
                    else record("$query rejected: error:${result.errorCode}.")
                } catch (failure: Exception) {
                    currentCoroutineContext().ensureActive()
                    record("$query failed: ${failure.message}. Remaining queries skipped.")
                    break
                }
            }
        }
    }

    internal override fun retired(cause: Throwable?) {
        if (cause != null) record("Post-connect actions interrupted: ${cause.message}.")
    }

    private fun record(message: String) {
        mutableResults.update { it + message }
    }
}
