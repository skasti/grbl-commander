package no.grblcommander.core.controller

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal fun postConnectOperation(
    reset: Boolean,
    queries: List<String>,
    startupResetSuppressed: Boolean,
): WorkflowOperation<List<String>> = WorkflowOperation(
    admission = { false },
    allowsCycleStart = false,
    needsFreshReportAfterRetirement = false,
) { session, epoch, publish ->
    val results = mutableListOf<String>()
    fun record(message: String) {
        results += message
        publish(results.toList())
    }
    if (startupResetSuppressed) record("Controller reset skipped: startup has no operator consent.")
    val queryEpoch = if (reset) {
        try {
            session.reset().getOrThrow().epoch.also { record("Controller reset synchronized.") }
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            record("Controller reset failed: ${failure.message}. Queries skipped.")
            return@WorkflowOperation results.toList()
        }
    } else epoch

    withCommands(session, queryEpoch) {
        for (query in queries) {
            try {
                val reply = execute(query)
                record(if (reply.accepted) "$query acknowledged." else "$query rejected: error:${reply.errorCode}.")
            } catch (failure: Exception) {
                currentCoroutineContext().ensureActive()
                record("$query failed: ${failure.message}. Remaining queries skipped.")
                break
            }
        }
    }
    results.toList()
}
