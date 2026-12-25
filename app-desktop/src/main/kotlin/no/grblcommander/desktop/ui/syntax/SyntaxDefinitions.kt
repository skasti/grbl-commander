package no.grblcommander.desktop.ui.syntax

import dev.textmate.grammar.Grammar
import dev.textmate.grammar.raw.GrammarReader
import dev.textmate.grammar.raw.RawGrammar
import dev.textmate.regex.JoniOnigLib
import dev.textmate.theme.Theme
import dev.textmate.theme.ThemeReader
import no.grblcommander.configuration.ConfigurationDirectory

private const val grammarFile = "gcode.tmLanguage.json"
private const val themeFile = "grbl-commander.tmTheme.json"

internal class SyntaxDefinitions private constructor(
    private val grammars: List<RawGrammar>,
    val theme: Theme,
) {
    private val byScope = grammars.associateBy { it.scopeName }

    fun language(filename: String?): RawGrammar? {
        if (filename == null) return grammars.first()
        val extension = filename.substringAfterLast('.', "")
        return grammars.lastOrNull { grammar ->
            grammar.fileTypes.orEmpty().any { it.removePrefix(".").equals(extension, ignoreCase = true) }
        }
    }

    // A Grammar has mutable compilation state. Each tokenizer gets its own instance.
    fun compile(language: RawGrammar) =
        Grammar(language.scopeName, language, JoniOnigLib(), grammarLookup = byScope::get)

    companion object {
        val bundled by lazy { read(emptyMap()) }

        fun load(directory: ConfigurationDirectory = ConfigurationDirectory("syntax")): SyntaxDefinitions {
            for (name in listOf(grammarFile, themeFile)) {
                attempt(name) { directory.file(name).createIfMissing(resource(name)) }
            }
            val files = attempt("syntax", directory::fileNames).orEmpty()
            return read(files.filter { it.endsWith(".tmLanguage.json") || it.endsWith(".tmTheme.json") }
                .mapNotNull { name -> attempt(name) { directory.file(name).load()?.let { name to it } } }.toMap())
        }

        private fun resource(name: String) = checkNotNull(SyntaxDefinitions::class.java.getResourceAsStream("/syntax/$name"))
            .bufferedReader().use { it.readText() }

        private fun read(files: Map<String, String>): SyntaxDefinitions {
            fun grammar(name: String) = files[name]?.let { json ->
                attempt(name) {
                    GrammarReader.readGrammar(json).also { raw ->
                        require(raw.scopeName.isNotBlank() && raw.patterns != null)
                        raw.fileTypes?.forEach { require(it.isNotBlank()) }
                    }
                }
            }
            val default = grammar(grammarFile) ?: GrammarReader.readGrammar(resource(grammarFile))
            val extra = files.keys.filter { it != grammarFile && it.endsWith(".tmLanguage.json") }
            val themes = files.keys.filter { it != themeFile && it.endsWith(".tmTheme.json") }
            val base = resource(themeFile)
            val theme = (themes.reversed() + themeFile).firstNotNullOfOrNull { name ->
                files[name]?.let { json ->
                    attempt(name) { ThemeReader.readTheme(base.byteInputStream(), json.byteInputStream()) }
                }
            } ?: ThemeReader.readTheme(base.byteInputStream())
            return SyntaxDefinitions(listOf(default) + extra.mapNotNull(::grammar), theme)
        }

        private fun <T> attempt(name: String, action: () -> T): T? = try {
            action()
        } catch (failure: Exception) {
            System.err.println("Ignoring syntax definition $name ($failure)")
            null
        }
    }
}
