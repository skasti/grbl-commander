package no.grblcommander.filesystem.grbl

import no.grblcommander.filesystem.grbl.GrblStorageException.Kind
import no.grblcommander.machine.session.MachineSession

internal suspend fun MachineSession.verifyMount(expected: GrblStorageReports.Mount, target: String, epoch: Long) {
    // Retained handles can outlive a mount. The deepest mount owns an absolute path.
    val actual = GrblStorageReports.mounts(request("\$FI", epoch))
        .filter { target == it.path || target.startsWith(it.path.trimEnd('/') + "/") }
        .maxByOrNull { it.path.length }
    if (actual?.path != expected.path || !actual.name.equals(expected.name, ignoreCase = true)) {
        throw GrblStorageException(Kind.NOT_MOUNTED, "The ${expected.name} mount at ${expected.path} changed")
    }
}

internal suspend fun MachineSession.request(command: String, epoch: Long): List<String> {
    val reply = executeLine(command, epoch)
    reply.errorCode?.let { reject(command, it) }
    return reply.responseLines
}

internal fun reject(command: String, code: Int): Nothing {
    val kind = when (code) {
        3, 53 -> Kind.UNSUPPORTED
        60, 61, 62, 84 -> Kind.MEDIA_ERROR
        63 -> Kind.DIRECTORY_UNAVAILABLE
        64, 65 -> Kind.NOT_MOUNTED
        77, 78 -> Kind.ACCESS_DENIED
        else -> Kind.REJECTED
    }
    throw GrblStorageException(kind, "$command rejected with error:$code", errorCode = code)
}
