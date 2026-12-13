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
            if (index < source.lastIndex || terminated) {
                append(endings.getOrNull(index) ?: endings.lastOrNull() ?: "\n")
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
