package no.grblcommander.machine.transport

import java.io.IOException
import kotlin.time.Duration
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * An exclusive view that drains the byte stream when closed.
 * The owner coordinates admission and disposal. [gate]
 * protects lease state and the owner's synchronous [onRelease] handover.
 */
internal class ExclusiveTransportLease(
    private val transport: MachineTransport,
    private val scope: CoroutineScope,
    private val gate: Any,
    private val reads: Mutex,
    private val writes: Mutex,
    private val recoveryQuietPeriod: Duration,
    private val onTransportFailure: (Throwable) -> Unit,
    private val onRelease: () -> Unit,
) : TransportLease {
    private val released = CompletableDeferred<Unit>()
    private var revoked = false

    override suspend fun awaitReleased() = released.await()

    private fun checkActive() {
        if (revoked) throw IOException("Transport lease is revoked")
        if (!transport.isConnected) {
            val error = IOException("Controller disconnected")
            onTransportFailure(error)
            throw error
        }
    }

    override suspend fun read(buffer: ByteArray): Int = withTransport(reads) {
        val count = transport.read(buffer)
        if (count < 0) {
            val error = IOException("Controller disconnected")
            onTransportFailure(error)
            throw error
        }
        count
    }

    override suspend fun write(bytes: ByteArray) = withTransport(writes) {
        transport.write(bytes)
    }

    private suspend fun <T> withTransport(lock: Mutex, io: suspend () -> T): T {
        synchronized(gate) { checkActive() }
        return lock.withLock {
            currentCoroutineContext().ensureActive()
            synchronized(gate) { checkActive() }
            try {
                val result = io()
                synchronized(gate) { checkActive() }
                result
            } catch (error: Throwable) {
                if (!transport.isConnected) onTransportFailure(error)
                throw error
            }
        }
    }

    override fun close(): Unit = synchronized(gate) {
        if (revoked) return
        revoked = true
        scope.launch { drainAndReturn() }
    }

    /** Called during owner disposal, when there is no handover to perform. */
    fun invalidate(): Unit = synchronized(gate) {
        revoked = true
        released.complete(Unit)
    }

    private suspend fun drainAndReturn() {
        try {
            // Let any started borrower I/O finish before measuring silence.
            writes.withLock {}
            reads.withLock { drainUntilQuiet() }
            synchronized(gate) { finishReturn() }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            onTransportFailure(error)
        }
    }

    private suspend fun drainUntilQuiet() {
        val buffer = ByteArray(1_024)
        var quietUntil = TimeSource.Monotonic.markNow() + recoveryQuietPeriod
        while (true) {
            currentCoroutineContext().ensureActive()
            // Confirm the quiet period with an empty poll started after it elapsed.
            val quietPeriodElapsed = quietUntil.hasPassedNow()
            when (transport.read(buffer)) {
                -1 -> throw IOException("Controller disconnected while draining a transport lease")
                0 -> if (quietPeriodElapsed) return
                else -> quietUntil = TimeSource.Monotonic.markNow() + recoveryQuietPeriod
            }
        }
    }

    private fun finishReturn() {
        if (released.isCompleted) return
        onRelease()
        released.complete(Unit)
    }
}
