package no.grblcommander.desktop.ui.components.dialogs

import no.grblcommander.desktop.ui.navigation.BottomSoftKeySlot
import no.grblcommander.desktop.ui.navigation.Screen
import no.grblcommander.machine.session.RealtimeOutcome

internal fun Screen<*>.showRealtimeFailure(action: String, outcome: RealtimeOutcome) {
    val message = when (outcome) {
        is RealtimeOutcome.Success -> return
        is RealtimeOutcome.Unavailable -> "The command was not sent. ${outcome.reason}"
        is RealtimeOutcome.Unconfirmed -> "The command outcome could not be confirmed. ${outcome.reason}"
    }
    if (screenStack.top !== this) return
    ModalDialog(
        title = action,
        message = message,
        cancellationResult = Unit,
        choices = mapOf(BottomSoftKeySlot.F1 to ModalDialog.Choice("OK", Unit)),
    ).open(this)
}
