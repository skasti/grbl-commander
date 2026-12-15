package no.grblcommander.core.controller

import java.util.Collections
import no.grblcommander.machine.protocol.GrblProtocol

/** Immutable source and correlation index. Wire text is prepared on demand. */
internal class LineProgram(lines: List<String>) {
    val source: List<String> = Collections.unmodifiableList(ArrayList(lines))
    private val generated = IntArray(source.size)
    val lineNumbers: Map<Int, Int>

    init {
        require(source.isNotEmpty()) { "An operation needs at least one line" }
        val positions = mutableMapOf<Int, Int>()
        val blocks = IntArray(source.size) { SKIP }
        var previous = -1
        var canGenerate = true
        source.forEachIndexed { index, line ->
            require(GrblProtocol.commandValidationError(line) == null) { "Invalid command at line ${index + 1}" }
            val block = stripComments(line).filterNot(Char::isWhitespace).uppercase()
            // System commands, program delimiters and block delete require their leading character.
            if (block.isEmpty() || block.startsWith('$') || block.startsWith('%')) return@forEachIndexed
            val count = block.count { it == 'N' }
            if (count == 0) {
                if (!block.startsWith('/')) blocks[index] = UNNUMBERED
                return@forEachIndexed
            }

            val numbers = numberWord.findAll(block).mapNotNull { it.groupValues[1].toIntOrNull() }
                .filter { it in 0..GrblProtocol.MAX_LINE_NUMBER }.toList()
            for (number in numbers) {
                if (number > 0) positions[number] = if (count == 1 && number !in positions) index + 1 else 0
            }
            val number = numbers.singleOrNull()
            if (count != 1 || number == null || number <= previous) {
                canGenerate = false
            } else {
                blocks[index] = number
                previous = number
            }
        }
        if (canGenerate) generateNumbers(blocks, positions)
        lineNumbers = positions.filterValues { it != 0 }
    }

    private fun generateNumbers(blocks: IntArray, positions: MutableMap<Int, Int>) {
        var next = 1
        for ((index, block) in blocks.withIndex()) {
            if (block == SKIP) continue
            if (block != UNNUMBERED) {
                next = block + 1
                continue
            }
            // Once we reach a reserved number, wait for its source row before advancing.
            if (next > GrblProtocol.MAX_LINE_NUMBER || next in positions) continue
            if (source[index].length + "N$next ".length > GrblProtocol.MAX_COMMAND_LENGTH) continue
            generated[index] = next
            positions[next++] = index + 1
        }
    }

    fun wire(index: Int): String {
        val number = generated[index]
        return if (number == 0) source[index] else "N$number ${source[index]}"
    }

    private companion object {
        private val numberWord = Regex("""N([0-9]+)(?=[A-Z]|$)""")
        private const val SKIP = -2
        private const val UNNUMBERED = -1
    }

    private fun stripComments(line: String): String = buildString {
        var depth = 0
        for (character in line) {
            when {
                character == '(' -> depth++
                character == ')' && depth > 0 -> depth--
                character == ';' && depth == 0 -> break
                depth == 0 -> append(character)
            }
        }
    }
}
