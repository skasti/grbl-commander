package no.grblcommander.machine.transport

import java.io.IOException
import kotlin.time.Duration
import kotlin.time.TimeSource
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
    private val onRelease: () -> Unit,
) : TransportLease {
    private val released = CompletableDeferred<Unit>()
    private var revoked = false

    override suspend fun awaitReleased() = released.await()

    private fun checkActive() {
        if (revoked) throw IOException("Transport lease is revoked")
    }

    override suspend fun read(buffer: ByteArray): Int = withTransport(reads) {
        transport.read(buffer)
    }

    override suspend fun write(bytes: ByteArray) = withTransport(writes) {
        transport.write(bytes)
    }

    private suspend fun <T> withTransport(lock: Mutex, io: suspend () -> T): T {
        synchronized(gate) { checkActive() }
        return lock.withLock {
            currentCoroutineContext().ensureActive()
            synchronized(gate) { checkActive() }
            io()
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
        } catch (_: IOException) {
            // The session detects connection loss when it resumes ordinary I/O.
        } finally {
            synchronized(gate) { finishReturn() }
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
