package no.grblcommander.machine.transport

import java.io.Closeable

/** Exclusive byte access to a connected session. Read follows the transport's bounded poll contract. */
interface TransportLease : Closeable {
    suspend fun read(buffer: ByteArray): Int
    suspend fun write(bytes: ByteArray)

    /** Wait until the stream returns to the session reader or the session ends. */
    suspend fun awaitReleased()

    /** Revoke access and start draining trailing bytes. Safe to call repeatedly. */
    override fun close()
}
