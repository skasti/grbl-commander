package no.grblcommander.machine.transport

import java.io.Closeable
import kotlin.time.Duration

/** Exclusive byte access to a connected session. Read follows the transport's bounded poll contract. */
interface TransportLease : Closeable {
    suspend fun read(buffer: ByteArray): Int
    suspend fun write(bytes: ByteArray)

    /** Replace the deadline with a finite positive duration measured from this call. */
    fun renew(duration: Duration)

    /**
     * Release after consuming the exchange's replies and confirming normal framing.
     * Call after all lease I/O has finished. A revoked view cannot confirm return.
     */
    fun releaseCleanly()

    /** Wait for raw access to end, including any drain after an unconfirmed return. */
    suspend fun awaitReleased()

    /** Revoke access and drain trailing bytes before returning the transport. */
    override fun close()
}
