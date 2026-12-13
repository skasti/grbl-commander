package no.grblcommander.desktop.mode.program

import kotlin.test.Test
import kotlin.test.assertEquals

class SourceFormatTest {
    @Test
    fun preservesBlankRowsAndMixedTerminatorsWhenReplacingOneLine() {
        val (source, format) = SourceFormat.decode("\uFEFF; ø\r\n\nM2\r".encodeToByteArray())
        assertEquals(listOf("; ø", "", "M2"), source)
        assertEquals("\uFEFF; ø\r\n\nM30\r", format.encode(source.dropLast(1) + "M30").decodeToString())
    }

    @Test
    fun appendsWithoutIntroducingAPhantomRowOrChangingTheFinalNewlinePolicy() {
        for ((input, expected) in listOf("" to "M2", "G0" to "G0\nM2", "G0\r\n" to "G0\r\nM2\r\n")) {
            val (source, format) = SourceFormat.decode(input.encodeToByteArray())
            assertEquals(expected, format.encode(source + "M2").decodeToString())
        }
    }
}
