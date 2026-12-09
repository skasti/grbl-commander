package no.grblcommander.machine.transport

import java.io.IOException
import kotlin.time.Duration
import kotlin.time.TimeSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * A revocable view of an owner-coordinated transport. Admission, transport
 * disposal and protocol recovery belong to the owner. [gate] protects both
 * lease state and the owner's synchronous [onReturn] handover.
 */
internal class RenewableTransportLease(
    private val transport: MachineTransport,
    private val scope: CoroutineScope,
    private val gate: Any,
    private val reads: Mutex,
    private val writes: Mutex,
    duration: Duration,
    private val onTransportFailure: (Throwable) -> Unit,
    private val onReturn: (clean: Boolean, writeAttempted: Boolean) -> Unit,
) : TransportLease {
    private var revoked = false
    private var inFlight = 0
    private var writeAttempted = false
    private var deadline = TimeSource.Monotonic.markNow() + duration
    private var expiration = scheduleExpiry()

    private fun scheduleExpiry(): Job {
        val scheduledDeadline = deadline
        return scope.launch {
            while (!scheduledDeadline.hasPassedNow()) delay(-scheduledDeadline.elapsedNow())
            synchronized(gate) {
                if (deadline == scheduledDeadline) revoke(clean = false)
            }
        }
    }

    override fun renew(duration: Duration) {
        require(duration.isFinite() && duration.isPositive())
        synchronized(gate) {
            checkActive()
            deadline = TimeSource.Monotonic.markNow() + duration
            expiration.cancel()
            expiration = scheduleExpiry()
        }
    }

    private fun checkActive() {
        if (revoked) throw IOException("Transport lease is revoked")
        if (!transport.isConnected) {
            val error = IOException("Controller disconnected")
            onTransportFailure(error)
            throw error
        }
        if (deadline.hasPassedNow()) revoke(clean = false)
        if (revoked) throw IOException("Transport lease is revoked")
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

    override suspend fun write(bytes: ByteArray) = withTransport(writes, writing = true) {
        transport.write(bytes)
    }

    private suspend fun <T> withTransport(lock: Mutex, writing: Boolean = false, io: suspend () -> T): T {
        synchronized(gate) { checkActive() }
        return lock.withLock {
            currentCoroutineContext().ensureActive()
            synchronized(gate) {
                checkActive()
                inFlight++
                if (writing) writeAttempted = true
            }
            try {
                val result = io()
                synchronized(gate) { checkActive() }
                result
            } catch (error: Throwable) {
                if (!transport.isConnected) onTransportFailure(error)
                throw error
            } finally {
                synchronized(gate) { inFlight-- }
            }
        }
    }

    override fun releaseCleanly() = synchronized(gate) {
        checkActive()
        if (inFlight != 0) throw IOException("Transport lease I/O is still in flight")
        revoke(clean = true)
    }

    override fun close() = synchronized(gate) { revoke(clean = false) }

    /** Called during owner disposal, when there is no handover to perform. */
    fun invalidate() = synchronized(gate) {
        revoked = true
        expiration.cancel()
    }

    private fun revoke(clean: Boolean) {
        if (revoked) return
        invalidate()
        onReturn(clean, writeAttempted)
    }
}
