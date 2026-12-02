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
    fun recordFailure(message: String) {
        record(message)
        session.reportDiagnostic(message, failure = true)
    }
    if (startupResetSuppressed) {
        val message = "Controller reset skipped: startup has no operator consent."
        record(message)
        session.reportDiagnostic(message)
    }
    val queryEpoch = if (reset) {
        try {
            session.resetAndGetEpoch().also { record("Controller reset synchronized.") }
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            recordFailure("Controller reset failed: ${failure.message}. Queries skipped.")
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
                recordFailure("$query failed: ${failure.message}. Remaining queries skipped.")
                break
            }
        }
    }
    results.toList()
}
