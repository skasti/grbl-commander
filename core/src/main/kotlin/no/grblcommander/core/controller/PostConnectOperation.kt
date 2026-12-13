package no.grblcommander.core.controller

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import no.grblcommander.machine.session.RealtimeCommand
import no.grblcommander.machine.session.RealtimeOutcome

internal fun postConnectOperation(
    reset: Boolean,
    queries: List<String>,
    startupResetSuppressed: Boolean,
    fullStatus: Boolean,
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

    if (fullStatus) {
        when (val outcome = session.sendRealtime(RealtimeCommand.STATUS_QUERY_ALL)) {
            is RealtimeOutcome.Success -> record("Full status report requested.")
            is RealtimeOutcome.Unavailable -> record("Full status request not sent: ${outcome.reason}")
            is RealtimeOutcome.Unconfirmed -> record("Full status request unconfirmed: ${outcome.reason}")
        }
    }
    if (queries.isEmpty()) return@WorkflowOperation results.toList()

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
