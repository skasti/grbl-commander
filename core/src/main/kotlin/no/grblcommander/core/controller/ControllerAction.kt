package no.grblcommander.core.controller

/** A live availability check and a request that validates admission again when invoked. */
interface ControllerAction<T> {
    val enabled: Boolean
    suspend operator fun invoke(): T
}

internal class DefaultControllerAction<T>(
    private val available: () -> Boolean,
    private val request: suspend () -> T,
) : ControllerAction<T> {
    override val enabled: Boolean get() = available()

    override suspend fun invoke(): T = request()
}
