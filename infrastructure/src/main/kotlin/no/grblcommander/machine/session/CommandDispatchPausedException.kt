package no.grblcommander.machine.session

/** An application dispatch gate closed before this command wrote any bytes. */
class CommandDispatchPausedException : IllegalStateException("Controller command dispatch is paused")
