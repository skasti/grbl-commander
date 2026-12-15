package no.grblcommander.machine.session

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ChannelResult
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import no.grblcommander.machine.transport.MachineTransport
import java.io.IOException
import kotlin.time.Duration

internal class InMemoryTransport(private val readPollTimeout: Duration? = null) : MachineTransport {
    private val input = Channel<ByteArray>(Channel.UNLIMITED)
    val writes = Channel<String>(Channel.UNLIMITED)
    var closed = false
        private set
    private var connected = false
    override val isConnected: Boolean get() = connected && !closed
    var autoStatus = true
    var autoReset = true
    var connectCount = 0
    var statusReport = "<Idle|MPos:0,0,0|FS:0,0>"
    var localWriteFailure: Throwable? = null
    var onWrite: (suspend (String) -> Unit)? = null
    var writeFailure = false
    private var remaining = byteArrayOf()
    override suspend fun connect() { check(!closed); connected = true; connectCount++ }
    @OptIn(ExperimentalCoroutinesApi::class)
    override suspend fun read(buffer: ByteArray): Int {
        if (remaining.isEmpty()) {
            // A timeout must not discard a reply already removed from the input channel.
            val result = select<ChannelResult<ByteArray>?> {
                input.onReceiveCatching { it }
                if (readPollTimeout != null) onTimeout(readPollTimeout) { null }
            } ?: return 0
            remaining = result.getOrNull() ?: return -1
        }
        val count = minOf(buffer.size, remaining.size)
        remaining.copyInto(buffer, endIndex = count)
        remaining = remaining.copyOfRange(count, remaining.size)
        return count
    }
    override suspend fun write(bytes: ByteArray) {
        if (closed || writeFailure) {
            close()
            throw IOException("write failed")
        }
        localWriteFailure?.let { localWriteFailure = null; throw it }
        val text = bytes.decodeToString()
        writes.send(text)
        onWrite?.invoke(text)
        if (text == "\u0018" && autoReset) emit("GrblHAL 1.1f ['$' for help]\r\n")
        if ((text == "?" || bytes.contentEquals(byteArrayOf(0x87.toByte()))) && autoStatus) emit("$statusReport\r\n")
    }
    suspend fun emit(text: String) = emit(text.toByteArray())
    suspend fun emit(bytes: ByteArray) { input.send(bytes) }
    fun disconnect() { connected = false; input.close() }
    override fun close() { closed = true; input.close() }
}
