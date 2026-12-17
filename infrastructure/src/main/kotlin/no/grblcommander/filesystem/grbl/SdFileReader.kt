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

internal class SdFileReader(private val session: MachineSession) : FileReader {
    override fun supports(mount: GrblStorageReports.Mount) = mount.isFatFs
    override fun supports(path: String) = '\\' !in path && GrblProtocol.commandValidationError(command(path)) == null

    private fun command(path: String) = "\$F<=$path"

    override suspend fun read(mount: GrblStorageReports.Mount, path: String, epoch: Long): ByteArray {
        if (!supports(path)) throw GrblStorageException(Kind.INVALID_PATH, "Cannot read controller path: $path")
        val size = session.legacyEntries(epoch).singleOrNull { it.path == path }?.size
            ?: throw GrblStorageException(Kind.FILE_NOT_FOUND, "Expected one SD file entry for $path")
        if (size > Int.MAX_VALUE) throw GrblStorageException(Kind.UNSUPPORTED, "SD file too large: $path")

        session.queryStatus()
        val dump = SdDump(size.toInt())
        val lease = session.acquireTransportLease(cleanup = { stream ->
            // A failed cleanup alone would still return the stream to ordinary parsing.
            try {
                dump.receive(stream, null)
            } finally {
                if (!dump.complete) session.close()
            }
        })
        val content = ByteArrayOutputStream()
        try {
            if (session.normalCommandEpoch != epoch + 1) {
                throw CommandCorrelationException("The SD listing belongs to an expired command epoch")
            }
            dump.start(lease, GrblProtocol.encodeCommand(command(path)))
            dump.receive(lease, content)
        } catch (error: IOException) {
            if (!dump.complete) session.close()
            if (error is GrblStorageException || error is CommandCorrelationException) throw error
            throw GrblStorageException(Kind.TRANSFER_FAILED, "Could not read $path. ${error.message}", cause = error)
        } finally {
            lease.close()
            withContext(NonCancellable) { lease.awaitReleased() }
        }
        currentCoroutineContext().ensureActive()
        return content.toByteArray()
    }
}

/** Keep the exact position across cancellation, including a partially received acknowledgment. */
private class SdDump(private var remaining: Int) {
    private val buffer = ByteArray(4096)
    private var trailerOffset = trailer.size
    private var deadline = TimeSource.Monotonic.markNow()
    val complete get() = trailerOffset == trailer.size

    suspend fun start(lease: TransportLease, bytes: ByteArray) {
        currentCoroutineContext().ensureActive()
        trailerOffset = 0
        withContext(NonCancellable) { lease.write(bytes) }
        deadline = TimeSource.Monotonic.markNow() + inactivityTimeout
    }

    suspend fun receive(lease: TransportLease, output: ByteArrayOutputStream?) {
        while (!complete) {
            currentCoroutineContext().ensureActive()
            if (deadline.hasPassedNow()) throw IOException("Timed out waiting for SD file data")
            // Finish each bounded transport poll and account for all consumed bytes before cancellation.
            val count = withContext(NonCancellable) { lease.read(buffer) }
            if (count < 0) throw IOException("Controller disconnected during SD file read")
            if (count == 0) continue
            deadline = TimeSource.Monotonic.markNow() + inactivityTimeout
            val payload = minOf(count, remaining)
            output?.write(buffer, 0, payload)
            remaining -= payload
            if (count - payload > trailer.size - trailerOffset) throw IOException("Unexpected data after SD file")
            for (index in payload until count) {
                if (buffer[index] != trailer[trailerOffset]) {
                    throw IOException("Unexpected SD file length or acknowledgment")
                }
                trailerOffset++
            }
        }
    }
}
