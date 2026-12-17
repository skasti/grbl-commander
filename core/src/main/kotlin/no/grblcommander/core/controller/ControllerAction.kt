package no.grblcommander.core.controller

/** Invocation rechecks admission and throws ControllerActionException on command failure. */
interface ControllerAction {
    val enabled: Boolean
    suspend operator fun invoke()
}

internal class DefaultControllerAction(
    private val available: () -> Boolean,
    private val request: suspend () -> Unit,
) : ControllerAction {
    override val enabled: Boolean get() = available()

    override suspend fun invoke() = request()
}
