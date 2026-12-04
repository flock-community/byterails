package community.flock.byterails.analysis

import java.io.File

/**
 * What byterails reads from a Java or Kotlin source file to place a violation: the package
 * statement, the imports, the lines that write a name out in full and the line that declares a
 * class. The file is read as text, not compiled. Comments and the contents of string and character
 * literals are blanked first, so a name in a comment or a string is never taken for code, and every
 * line keeps its number.
 */
class SourceText(source: String, kotlin: Boolean) {

    /**
     * One import statement. [name] is what it imports, without backticks: a class, a member such as
     * `org.acme.Util.format` for a static import or a Kotlin top-level function, or for a wildcard the
     * package or class before the `.*`.
     */
    data class Import(val line: Int, val name: String, val wildcard: Boolean, val static: Boolean, val alias: String?) {
        /** The statement as the source writes it, without the semicolon: `import static org.acme.Util.*`. */
        val statement: String get() = buildString {
            append("import ")
            if (static) append("static ")
            append(name)
            if (wildcard) append(".*")
            alias?.let { append(" as ").append(it) }
        }
    }

    private val code = blank(source, kotlin)

    /** The offset at which every line starts, the first line at index 0. */
    private val lineStarts: IntArray = buildList {
        add(0)
        code.forEachIndexed { i, c -> if (c == '\n') add(i + 1) }
    }.toIntArray()

    private val packageMatch = PACKAGE.find(code)

    /** The line of the package statement, or null for a file in the default package. */
    val packageLine: Int? = packageMatch?.let { lineOf(it.groups[1]!!.range.first) }

    private val importMatches = IMPORT.findAll(code).toList()

    val imports: List<Import> = importMatches.map { match ->
        Import(
            line = lineOf(match.groups[2]!!.range.first),
            name = dotted(match.groups[2]!!.value),
            wildcard = match.groups[3] != null,
            static = match.groups[1] != null,
            alias = match.groups[4]?.value?.replace("`", ""),
        )
    }

    /** The package and import statements: a name written there is not a name the code writes out in full. */
    private val header: List<IntRange> = listOfNotNull(packageMatch?.range) + importMatches.map { it.range }

    /**
     * The lines whose code writes [name] out in full, `org.acme.Order` as a whole name and not as the
     * tail of a longer one, outside the package and import statements; in order, each line once.
     */
    fun qualifiedLines(name: String): List<Int> {
        val pattern = Regex(NOT_AFTER_NAME + name.split('.').joinToString("""[ \t]*\.[ \t]*""") { Regex.escape(it) } + NOT_BEFORE_NAME)
        return pattern.findAll(code)
            .filter { match -> header.none { match.range.first in it } }
            .map { lineOf(it.range.first) }
            .distinct()
            .toList()
    }

    /** The line that declares the class, interface, object, enum or record named [simpleName], or null when the file has none. */
    fun declarationLine(simpleName: String): Int? {
        val pattern = Regex("""(?<![\p{L}\p{N}_\x24])(?:class|interface|object|enum|record)[ \t]+""" + Regex.escape(simpleName) + NOT_BEFORE_NAME)
        return pattern.find(code)?.let { lineOf(it.range.first) }
    }

    /** The 1-based line of [offset]. */
    private fun lineOf(offset: Int): Int {
        val index = lineStarts.binarySearch(offset)
        return if (index >= 0) index + 1 else -index - 1
    }

    companion object {
        // `\x24` is the dollar sign, which a Kotlin string would read as the start of a template.
        private const val NAME = """[\p{L}_\x24`][\p{L}\p{N}_\x24`]*"""

        private const val DOTTED = """$NAME(?:[ \t]*\.[ \t]*$NAME)*"""

        private const val NOT_AFTER_NAME = """(?<![\p{L}\p{N}_\x24.`])"""

        private const val NOT_BEFORE_NAME = """(?![\p{L}\p{N}_\x24`])"""

        private val PACKAGE = Regex("""(?m)^[ \t]*package[ \t]+($DOTTED)""")

        /** An import at the start of a line or after the semicolon of another, as Java allows. */
        private val IMPORT = Regex("""(?m)(?:^|;)[ \t]*import[ \t]+(static[ \t]+)?($DOTTED)([ \t]*\.[ \t]*\*)?(?:[ \t]+as[ \t]+($NAME))?""")

        /**
         * The source of [file], or null when it is not a readable file. Only a full path is read: a bare
         * file name, which a run without source directories names a source file by, says nothing about
         * where the file lies.
         */
        fun read(file: File): SourceText? {
            if (!file.isAbsolute || !file.isFile) return null
            val text = try {
                file.readText()
            } catch (e: java.io.IOException) {
                return null
            }
            return SourceText(text, kotlin = file.name.endsWith(".kt") || file.name.endsWith(".kts"))
        }

        /** `org . acme.`Order`` as `org.acme.Order`. */
        private fun dotted(written: String): String = written.split('.').joinToString(".") { it.trim().replace("`", "") }

        /**
         * [source] with every comment and the contents of every string and character literal replaced by
         * spaces, line breaks kept. A Kotlin block comment may nest; a Java one ends at the first closing delimiter.
         */
        internal fun blank(source: String, kotlin: Boolean): String {
            val out = StringBuilder(source.length)
            val n = source.length
            var i = 0

            fun hide(until: Int) {
                while (i < until) {
                    val c = source[i++]
                    out.append(if (c == '\n' || c == '\r') c else ' ')
                }
            }

            while (i < n) {
                val c = source[i]
                when {
                    source.startsWith("//", i) -> hide(source.indexOf('\n', i).let { if (it < 0) n else it })
                    source.startsWith("/*", i) -> {
                        var depth = 0
                        var j = i
                        while (j < n) {
                            when {
                                source.startsWith("/*", j) && (kotlin || depth == 0) -> { depth++; j += 2 }
                                source.startsWith("*/", j) -> { depth--; j += 2; if (depth == 0) break }
                                else -> j++
                            }
                        }
                        hide(j)
                    }
                    source.startsWith("\"\"\"", i) -> {
                        // A Kotlin raw string or a Java text block; the last three quotes of a run close it.
                        var j = i + 3
                        while (j < n && !source.startsWith("\"\"\"", j)) j += if (!kotlin && source[j] == '\\') 2 else 1
                        while (j + 3 < n && source[j + 3] == '"') j++
                        hide(minOf(n, j + 3))
                    }
                    c == '"' || c == '\'' -> {
                        // A string or character literal ends at its closing quote, or at the end of the line when it has none.
                        var j = i + 1
                        while (j < n && source[j] != c && source[j] != '\n') j += if (source[j] == '\\') 2 else 1
                        hide(minOf(n, if (j < n && source[j] == c) j + 1 else j))
                    }
                    else -> {
                        out.append(c)
                        i++
                    }
                }
            }
            return out.toString()
        }
    }
}
