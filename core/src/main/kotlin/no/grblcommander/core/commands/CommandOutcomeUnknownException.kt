package no.grblcommander.core.commands

import java.io.IOException

/** A submitted line may have reached the controller without a correlated reply. */
class CommandOutcomeUnknownException(cause: Exception) : IOException(
    "Controller command outcome unknown: ${cause.message}", cause,
)
