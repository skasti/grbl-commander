package no.grblcommander.machine.transport

import java.io.Closeable

/**
 * Exclusive byte access to a session. Admitted I/O returns the transport's results,
 * including read timeout and EOF values, and propagates transport exceptions.
 */
interface TransportLease : Closeable {
    suspend fun read(buffer: ByteArray): Int
    suspend fun write(bytes: ByteArray)

    /** Wait until the stream returns to the session reader or the session ends. */
    suspend fun awaitReleased()

    /** Revoke access and start draining trailing bytes. Safe to call repeatedly. */
    override fun close()
}
