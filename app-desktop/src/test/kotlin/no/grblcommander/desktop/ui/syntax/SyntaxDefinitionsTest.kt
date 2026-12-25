package no.grblcommander.desktop.ui.syntax

import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import no.grblcommander.configuration.ConfigurationDirectory
import org.junit.jupiter.api.io.TempDir

class SyntaxDefinitionsTest {
    @TempDir lateinit var root: Path

    @Test fun `seed each missing file and preserve invalid user definitions across restarts`() {
        val directory = ConfigurationDirectory("syntax", root)
        val grammar = directory.file("gcode.tmLanguage.json")
        val theme = directory.file("grbl-commander.tmTheme.json")
        grammar.createIfMissing(" { broken\r\n")
        val first = SyntaxDefinitions.load(directory)
        assertNotNull(theme.load())
        assertEquals(" { broken\r\n", grammar.load())
        assertEquals("source.gcode", first.language("job.NC")?.scopeName)
        val other = ConfigurationDirectory("other", root)
        other.file("grbl-commander.tmTheme.json").createIfMissing("invalid")
        assertEquals("GRBL Commander", SyntaxDefinitions.load(other).theme.name)
        assertNotNull(other.file("gcode.tmLanguage.json").load())
        assertEquals("invalid", other.file("grbl-commander.tmTheme.json").load())
    }

    @Test fun `discover additional definitions and reload changes`() {
        val directory = ConfigurationDirectory("syntax", root)
        val extra = directory.file("demo.tmLanguage.json")
        extra.createIfMissing("""{"scopeName":"source.demo","patterns":[],"fileTypes":["demo"]}""")
        directory.file("extra.tmTheme.json").createIfMissing(
            """{"name":"Demo","tokenColors":[{"scope":"comment","settings":{"foreground":"#FF0099"}}]}"""
        )
        val definitions = SyntaxDefinitions.load(directory)
        assertEquals("source.demo", definitions.language("abc.DEMO")?.scopeName)
        assertEquals(0xFFFF0099L, definitions.theme.match(listOf("comment.block")).foreground)
        extra.save("invalid")
        assertNull(SyntaxDefinitions.load(directory).language("abc.demo"))
    }

    @Test fun `compact words and owner macro forms retain distinct scopes`() {
        val definitions = SyntaxDefinitions.bundled
        val language = assertNotNull(definitions.language(null))
        for (ext in listOf("nc", "gcode", "macro")) assertSame(language, definitions.language("test.$ext"))
        assertNull(definitions.language("notes.txt"))
        val grammar = definitions.compile(language)
        fun scopes(line: String) = grammar.tokenizeLine(line).tokens.associate {
            line.substring(it.startIndex, it.endIndex.coerceAtMost(line.length)) to it.scopes.last()
        }
        val words = scopes("G1X10M3 (part) ; stop")
        assertEquals("keyword.other.command.gcode", words["G"])
        assertEquals("keyword.other.command.gcode", words["M"])
        assertEquals("variable.parameter.gcode", words["X"])
        assertEquals("constant.numeric.gcode", words["10"])
        assertEquals("comment.block.gcode", words["(part)"])
        assertEquals("comment.line.semicolon.gcode", words["; stop"])
        val macro = scopes("o51 if [EXISTS[#<_scnc_config>] AND #1 GE 0]")
        assertEquals("entity.name.function.gcode", macro["o51"])
        assertEquals("keyword.control.gcode", macro["if"])
        assertEquals("variable.other.gcode", macro["#<_scnc_config>"])
        assertEquals("variable.other.gcode", macro["#1"])
        assertEquals("keyword.operator.gcode", macro["GE"])
        assertEquals("variable.other.gcode", scopes("(&[#<desc_register>]=T#<tool>)")["&"])
    }
}
