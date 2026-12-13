package no.grblcommander.filesystem.grbl

import no.grblcommander.filesystem.grbl.GrblStorageException.Kind.MALFORMED_RESPONSE

internal object GrblStorageReports {
    private const val FS_STREAM_ENTRY_BUFFER_SIZE = 80
    private const val FS_STREAM_MAX_UNMARKED_NAME_LENGTH = 40

    /** The path has already been validated as ASCII and includes the directory prefix. */
    fun canReportFile(path: String, name: String): Boolean {
        // FS stream v1.17 reports uint32_t sizes and may append |UNUSABLE.
        // Recursive mode reports the absolute path, so budget for it in either mode.
        val unusable = name.length > FS_STREAM_MAX_UNMARKED_NAME_LENGTH || name.any { it in "?!~" }
        val marker = if (unusable) "|UNUSABLE" else ""
        val report = "[FILE:$path|SIZE:${UInt.MAX_VALUE}$marker]\r\n"
        return report.length < FS_STREAM_ENTRY_BUFFER_SIZE // Leave space for snprintf's trailing NUL.
    }

    data class Entry(val path: String, val size: Long?)

    data class Mount(val name: String, val path: String) {
        val isFatFs: Boolean get() = name.equals("FatFs", ignoreCase = true)
        val isLittleFs: Boolean get() = name.equals("LittleFS", ignoreCase = true)
    }

    private val mount = Regex("""\[FS:([^@]+)@(/.*?)(?: size \d+(?:\.\d+)? [KMGT]?B, free \d+(?:\.\d+)? [KMGT]?B)?\]""")
    private val entry = Regex("""\[FILE:(.+)\|SIZE:(-1|[0-9]+)(?:\|UNUSABLE)?\]""")

    fun mounts(lines: List<String>): List<Mount> = lines.filter { it.startsWith("[FS:") }.map { line ->
        val (name, path) = mount.matchEntire(line)?.destructured ?: malformed(line)
        Mount(name, absolutePath(path))
    }.distinctBy(Mount::path)

    fun workingDirectory(lines: List<String>): String {
        val line = lines.filter { it.startsWith("[CWD:") }.singleOrNull()
            ?: throw GrblStorageException(MALFORMED_RESPONSE, "Expected one grblHAL working directory report")
        if (!line.endsWith(']')) malformed(line)
        return absolutePath(line.substring(5, line.lastIndex))
    }

    fun entries(lines: List<String>): List<Entry> = lines.filter { it.startsWith("[FILE:") }.map { line ->
        val (path, bytes) = entry.matchEntire(line)?.destructured ?: malformed(line)
        Entry(path, if (bytes == "-1") null else bytes.toLongOrNull() ?: malformed(line))
    }

    fun segments(path: String): List<String> = path.split('/').also { parts ->
        if (parts.any { it.isEmpty() || it == "." || it == ".." }) malformed(path)
    }

    private fun absolutePath(path: String): String {
        if (!path.startsWith('/')) malformed(path)
        val normalized = path.trimEnd('/').ifEmpty { "/" }
        if (normalized != "/") segments(normalized.removePrefix("/"))
        return normalized
    }

    private fun malformed(record: String): Nothing =
        throw GrblStorageException(MALFORMED_RESPONSE, "Malformed grblHAL storage report: $record")
}
