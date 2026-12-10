package no.grblcommander.machine.transport

import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * An exclusive view that keeps the byte stream reserved during consumer cleanup.
 * The owner coordinates admission and disposal. [gate]
 * protects lease state and the owner's synchronous [onRelease] handover.
 */
internal class ExclusiveTransportLease(
    private val transport: MachineTransport,
    private val scope: CoroutineScope,
    private val gate: Any,
    private val reads: Mutex,
    private val writes: Mutex,
    private val cleanup: (suspend (TransportLease) -> Unit)?,
    private val onRelease: () -> Unit,
) : TransportLease {
    private val released = CompletableDeferred<Unit>()
    private var closing = false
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
        if (closing || revoked) return
        closing = true
        scope.launch { cleanupAndReturn() }
    }

    /** Called during owner disposal, when there is no handover to perform. */
    fun invalidate(): Unit = synchronized(gate) {
        revoked = true
        released.complete(Unit)
    }

    private suspend fun cleanupAndReturn() {
        try {
            awaitInFlightIo()
            currentCoroutineContext().ensureActive()
            if (synchronized(gate) { !revoked }) cleanup?.invoke(this)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // The borrower owns cleanup errors. Handover still runs below.
        } finally {
            synchronized(gate) { revoked = true }
            if (!released.isCompleted) {
                // A cancelled cleanup must still wait for admitted I/O before handover.
                withContext(NonCancellable) {
                    awaitInFlightIo()
                    synchronized(gate) { finishReturn() }
                }
            }
        }
    }

    private suspend fun awaitInFlightIo() {
        writes.withLock {}
        reads.withLock {}
    }

    private fun finishReturn() {
        if (released.isCompleted) return
        onRelease()
        released.complete(Unit)
    }
}
