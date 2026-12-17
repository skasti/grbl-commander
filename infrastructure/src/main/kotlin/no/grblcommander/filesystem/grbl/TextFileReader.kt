package no.grblcommander.filesystem.grbl

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import no.grblcommander.filesystem.grbl.GrblStorageException.Kind
import no.grblcommander.machine.protocol.GrblProtocol
import no.grblcommander.machine.session.CommandCorrelationException
import no.grblcommander.machine.session.MachineSession
import no.grblcommander.machine.transport.TransportLease
import java.io.ByteArrayOutputStream
import java.io.IOException
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

private val inactivityTimeout = 400.milliseconds
private val trailer = "ok\r\n".encodeToByteArray()

internal class TextFileReader(private val session: MachineSession) : FileReader {
    override fun supports(file: GrblFile) =
        '\\' !in file.path && GrblProtocol.commandValidationError(command(file.path)) == null

    private fun command(path: String) = "\$F<=$path"

    override suspend fun read(file: GrblFile, epoch: Long): ByteArray {
        val path = file.path
        session.queryStatus()
        val dump = TextDump()
        val lease = session.acquireTransportLease(cleanup = { stream ->
            // A failed cleanup alone would still return the stream to ordinary parsing.
            try {
                dump.receive(stream, discard = true)
            } finally {
                if (!dump.complete) session.close()
            }
        })
        try {
            if (session.normalCommandEpoch != epoch + 1) {
                throw CommandCorrelationException("The file read belongs to an expired command epoch")
            }
            dump.start(lease, GrblProtocol.encodeCommand(command(path)))
            dump.receive(lease)
        } catch (error: IOException) {
            if (!dump.complete) session.close()
            if (error is GrblStorageException || error is CommandCorrelationException) throw error
            throw GrblStorageException(Kind.TRANSFER_FAILED, "Could not read $path. ${error.message}", cause = error)
        } finally {
            lease.close()
            withContext(NonCancellable) { lease.awaitReleased() }
        }
        currentCoroutineContext().ensureActive()
        return dump.content()
    }
}

/** Keep the exact position across cancellation, including a partially received acknowledgment. */
private class TextDump : ByteArrayOutputStream() {
    private val buffer = ByteArray(4096)
    private var deadline = TimeSource.Monotonic.markNow()
    var complete = true
        private set

    fun content(): ByteArray = buf.copyOf(count - trailer.size)

    suspend fun start(lease: TransportLease, bytes: ByteArray) {
        currentCoroutineContext().ensureActive()
        complete = false
        withContext(NonCancellable) { lease.write(bytes) }
        deadline = TimeSource.Monotonic.markNow() + inactivityTimeout
    }

    suspend fun receive(lease: TransportLease, discard: Boolean = false) {
        while (!complete) {
            currentCoroutineContext().ensureActive()
            if (deadline.hasPassedNow()) throw IOException("Timed out waiting for file data")
            // Finish each bounded transport poll and account for all consumed bytes before cancellation.
            val received = withContext(NonCancellable) { lease.read(buffer) }
            if (received < 0) throw IOException("Controller disconnected during file read")
            if (received == 0) continue
            deadline = TimeSource.Monotonic.markNow() + inactivityTimeout
            write(buffer, 0, received)
            // The acknowledgment may span reads or follow the final program byte directly.
            val start = count - trailer.size
            complete = start >= 0 && trailer.indices.all { buf[start + it] == trailer[it] }
            if (discard && start > 0) {
                buf.copyInto(buf, 0, start, count)
                count = trailer.size
            }
        }
    }
}
