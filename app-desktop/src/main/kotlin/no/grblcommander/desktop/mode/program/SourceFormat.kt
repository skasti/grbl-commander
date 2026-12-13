package no.grblcommander.desktop.mode.program

/** Keep UTF-8 metadata and line endings separate from editable rows. */
internal class SourceFormat(
    private val bom: Boolean = false,
    private val endings: List<String> = emptyList(),
    private val terminated: Boolean = false,
) {
    fun encode(source: List<String>): ByteArray = buildString {
        if (bom) append('\uFEFF')
        source.forEachIndexed { index, line ->
            append(line)
            // An empty final row needs its own terminator to survive reopening.
            if (index < source.lastIndex || terminated || line.isEmpty()) {
                val ending = endings.getOrNull(index) ?: endings.lastOrNull() ?: "\n"
                // Clearing a row between CR and LF must not merge them into a single CRLF.
                append(if (ending == "\n" && lastOrNull() == '\r') "\r\n" else ending)
            }
        }
    }.encodeToByteArray()

    companion object {
        private val newline = Regex("\r\n|\r|\n")

        fun decode(bytes: ByteArray): Pair<List<String>, SourceFormat> {
            val text = bytes.decodeToString(throwOnInvalidSequence = true)
            val bom = text.startsWith('\uFEFF')
            var start = if (bom) 1 else 0
            val lines = mutableListOf<String>()
            val endings = mutableListOf<String>()
            for (match in newline.findAll(text)) {
                lines.add(text.substring(start, match.range.first))
                endings.add(match.value)
                start = match.range.last + 1
            }
            if (start < text.length) lines.add(text.substring(start))
            return lines to SourceFormat(bom, endings, endings.isNotEmpty() && start == text.length)
        }
    }
}
