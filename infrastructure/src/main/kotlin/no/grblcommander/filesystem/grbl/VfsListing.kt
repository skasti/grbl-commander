package no.grblcommander.filesystem.grbl

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import no.grblcommander.filesystem.FileSystemEntry
import no.grblcommander.filesystem.grbl.GrblStorageException.Kind
import no.grblcommander.machine.protocol.GrblProtocol
import no.grblcommander.machine.session.CommandCorrelationException
import no.grblcommander.machine.session.MachineSession

internal class VfsListing(private val session: MachineSession) : ListProvider {
    private var mounts = emptyList<GrblStorageReports.Mount>()

    override suspend fun roots(epoch: Long): List<String> {
        mounts = readMounts(epoch)
        return mounts.map { it.path }
    }

    private suspend fun readMounts(epoch: Long) = GrblStorageReports.mounts(session.request("\$FI", epoch))

    fun mountFor(path: String) = mounts.resolve(path)

    private fun List<GrblStorageReports.Mount>.resolve(path: String) =
        filter { path == it.path || path.startsWith(it.path.trimEnd('/') + "/") }
            .maxByOrNull { it.path.length }

    suspend fun verifyMount(path: String, epoch: Long) {
        val expected = mountFor(path)
        val actual = readMounts(epoch).resolve(path)
        if (expected == null || actual?.path != expected.path || !actual.name.equals(expected.name, ignoreCase = true)) {
            throw GrblStorageException(Kind.NOT_MOUNTED, "The mount for $path changed")
        }
    }

    override fun supports(path: String) = directoryPathSupported(path)

    private suspend fun readEntries(epoch: Long) = GrblStorageReports.entries(session.request("\$F+", epoch))

    override suspend fun list(folder: GrblFolder, epoch: Long): List<FileSystemEntry> {
        val target = folder.path
        val original = workingDirectory(epoch)
        if (target == original) return folder.children(original, readEntries(epoch))

        val change = directoryCommand(target)
        val restore = directoryCommand(original)
        // On current VFS builds "/" can be a hidden placeholder which rejects $CWD.
        // Confirm that it can be restored before leaving it when no mount at "/" was reported.
        if (original == "/" && mountFor("/") == null) session.request(restore, epoch)
        currentCoroutineContext().ensureActive()

        var restoreRequired = false
        var failure: Throwable? = null
        try {
            // Settle each admitted exchange without abandoning its acknowledgment. Cancellation
            // can then restore CWD in the same epoch before another listing enters.
            withContext(NonCancellable) {
                val reply = session.executeLine(
                    change, epoch,
                    onUncertainWrite = { restoreRequired = true },
                    onSent = { restoreRequired = true },
                )
                reply.errorCode?.let { code ->
                    if (code == 3 || code == 53) restoreRequired = false
                    reject(change, code)
                }
            }
            currentCoroutineContext().ensureActive()
            val cwd = withContext(NonCancellable) { workingDirectory(epoch) }
            currentCoroutineContext().ensureActive()
            val entries = withContext(NonCancellable) { readEntries(epoch) }
            currentCoroutineContext().ensureActive()
            return folder.children(cwd, entries)
        } catch (error: Throwable) {
            failure = error
            throw error
        } finally {
            if (restoreRequired) {
                try {
                    if (session.normalCommandEpoch != epoch) {
                        throw CommandCorrelationException("The directory change belongs to an expired command epoch")
                    }
                    withContext(NonCancellable) { session.request(restore, epoch) }
                } catch (error: Exception) {
                    val restoreFailure = GrblStorageException(
                        Kind.RESTORE_FAILED, "Could not restore controller working directory to $original", cause = error,
                    )
                    if (failure == null) throw restoreFailure
                    failure.addSuppressed(restoreFailure)
                }
            }
        }
    }

    private suspend fun workingDirectory(epoch: Long) = GrblStorageReports.workingDirectory(session.request("\$PWD", epoch))

    private fun directoryCommand(path: String): String =
        "\$CWD=$path".takeIf { directoryPathSupported(path) }
            ?: throw GrblStorageException(Kind.INVALID_PATH, "Cannot send controller directory path: $path")

    private fun directoryPathSupported(path: String): Boolean =
        '\\' !in path && GrblProtocol.commandValidationError("\$CWD=$path") == null
}
