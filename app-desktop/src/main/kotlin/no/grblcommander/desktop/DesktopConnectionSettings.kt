package no.grblcommander.desktop

import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import no.grblcommander.core.connection.ControllerEndpointDraft
import no.grblcommander.core.connection.ControllerSettings
import no.grblcommander.core.controller.Controller
import no.grblcommander.machine.session.MachineSnapshot

class DesktopConnectionSettings(
    val connection: Controller,
    private val settings: ControllerSettings,
    scope: CoroutineScope,
) {
    val savedDraft get() = settings.savedDraft
    private val startupFailure = MutableStateFlow<String?>(null)
    internal val startupError = startupFailure.asStateFlow()
    private val startupAllowed = AtomicBoolean(true)
    private val startup = scope.launch(start = CoroutineStart.LAZY) {
        try {
            settings.load()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            startupFailure.value = failure.message ?: "Could not load controller settings"
            return@launch
        }
        val endpoint = settings.configuration.value ?: return@launch
        if (!startupAllowed.compareAndSet(true, false)) return@launch
        try {
            connection.connect(endpoint, Controller.ConnectionIntent.STARTUP)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Controller publishes connection failures.
        } catch (failure: LinkageError) {
            startupFailure.value = "Serial driver unavailable: ${failure.message.orEmpty()}"
        }
    }

    fun presentationReady(): Job = startup.also { it.start() }
    suspend fun stopStartup() { startup.cancelAndJoin() }
    suspend fun load() = settings.load()
    suspend fun discoverSerialPorts() = settings.discoverSerialPorts()
    suspend fun save(draft: ControllerEndpointDraft) {
        draft.endpoint()
        // Save supersedes delayed startup without closing an already admitted handshake.
        startupAllowed.set(false)
        settings.save(draft)
    }

    val requiresInterruptionConfirmation: Boolean get() = connection.state.value.let {
        it.connection in setOf(
            MachineSnapshot.Connection.CONNECTED, MachineSnapshot.Connection.CONNECTING,
        )
    }

    /** Reports successful handshake in the caller's context before persisting the endpoint. */
    suspend fun connect(
        draft: ControllerEndpointDraft,
        interruptionConfirmed: Boolean = false,
        resetConfirmed: Boolean = false,
        onHandshakeComplete: () -> Unit = {},
    ) {
        val endpoint = draft.endpoint() // Validate before any connection lifecycle action.
        check(interruptionConfirmed || !requiresInterruptionConfirmation) { "Confirm interruption of the current connection first" }
        check(!endpoint.postConnect.resetController || resetConfirmed) { "Confirm controller reset for this connection first" }
        stopStartup()
        connection.connect(endpoint, resetConfirmed = resetConfirmed)
        onHandshakeComplete()
        // The handshake has completed. A storage failure must not hide actual connected health.
        try { settings.save(draft) }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (error: Exception) { throw IOException("Controller connected, but settings could not be saved: ${error.message}", error) }
    }

    suspend fun disconnect(interruptionConfirmed: Boolean = false) {
        check(interruptionConfirmed || !requiresInterruptionConfirmation) { "Confirm interruption of the current connection first" }
        stopStartup()
        connection.disconnect()
    }
}
