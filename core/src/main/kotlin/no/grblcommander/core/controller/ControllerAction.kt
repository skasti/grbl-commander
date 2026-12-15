package no.grblcommander.core.controller

/** A live availability check and a request that validates admission again when invoked. */
class ControllerAction<T> internal constructor(
    private val available: () -> Boolean,
    private val request: suspend () -> T,
) {
    val enabled: Boolean get() = available()

    suspend operator fun invoke(): T = request()
}
