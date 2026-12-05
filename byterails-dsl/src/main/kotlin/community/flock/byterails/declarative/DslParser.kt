package community.flock.byterails.declarative

/** Where something stands in a rules file: the line and the column, both counted from one. */
internal data class Position(val line: Int, val column: Int)

/** `name(arguments) { block }`. [arguments] is null without parentheses, [block] without braces. */
internal class Call(val name: String, val position: Position, val arguments: List<Argument>?, val block: List<Call>?)

/** A string argument, by position or by [name] as in `pkg(name = "domain")`. */
internal class Argument(val name: String?, val value: String, val position: Position)

internal class DslSyntaxError(val position: Position, message: String) : RuntimeException(message)

/**
 * Reads a `byterails.dsl` file: the declarative variant of `byterails.kts`. It has the syntax of
 * Kotlin and holds calls only, `name("text") { ... }`, with string arguments and blocks of more
 * calls, so that the same text is a valid `byterails.kts`. Comments, escapes, raw strings, named
 * arguments, trailing commas and `;` are read the way Kotlin reads them. Anything else is Kotlin
 * code, and reported as such: a file that needs it is a `byterails.kts`.
 *
 * This is the grammar the language server of flock-community/dsl-lang highlights and checks.
 */
internal class DslParser(private val text: String) {
    private var offset = 0
    private var line = 1
    private var lineStart = 0

    /** @throws DslSyntaxError at the first thing in the file that is not a call. */
    fun parse(): List<Call> = statements(inBlock = false)

    private val here: Position get() = Position(line, offset - lineStart + 1)

    private val atEnd: Boolean get() = offset >= text.length

    private fun peek(ahead: Int = 0): Char? = text.getOrNull(offset + ahead)

    private fun advance(count: Int = 1) {
        repeat(count) {
            if (text[offset] == '\n') {
                line++
                lineStart = offset + 1
            }
            offset++
        }
    }

    private fun fail(position: Position, message: String): Nothing = throw DslSyntaxError(position, message)

    /** For what Kotlin would take and a declarative file does not. */
    private fun kotlinOnly(position: Position, what: String): Nothing =
        fail(position, "$what is Kotlin code, and a .dsl file holds calls with string arguments and blocks only; name the file byterails.kts to program in it")

    /** Skips whitespace and comments, and tells whether a line break was among them. */
    private fun skipTrivia(): Boolean {
        var lineBreak = false
        while (!atEnd) {
            val c = text[offset]
            when {
                c == '\n' || c == '\r' -> {
                    lineBreak = true
                    advance()
                }
                c == ' ' || c == '\t' || c == '\u000C' || c == '﻿' -> advance()
                c == '/' && peek(1) == '/' -> while (!atEnd && text[offset] != '\n') advance()
                c == '/' && peek(1) == '*' -> blockComment()
                else -> return lineBreak
            }
        }
        return lineBreak
    }

    /** Kotlin's block comments nest. */
    private fun blockComment() {
        val start = here
        advance(2)
        var depth = 1
        while (!atEnd) {
            when {
                text.startsWith("/*", offset) -> {
                    depth++
                    advance(2)
                }
                text.startsWith("*/", offset) -> {
                    advance(2)
                    if (--depth == 0) return
                }
                else -> advance()
            }
        }
        fail(start, "missing '*/' to end the comment")
    }

    private fun statements(inBlock: Boolean): List<Call> {
        val result = mutableListOf<Call>()
        // A statement ends at a line break or a semicolon: two on one line need a semicolon between them.
        var separated = true
        while (true) {
            if (skipTrivia()) separated = true
            when (peek()) {
                null -> return result
                '}' -> if (inBlock) return result else fail(here, "unexpected '}': there is no '{' that it closes")
                ';' -> {
                    advance()
                    separated = true
                    continue
                }
                else -> Unit
            }
            if (!separated) {
                if (peek() == '.' || peek() == '=' || peek() == '+') kotlinOnly(here, "'${peek()}' after a call")
                fail(here, "expected a line break or ';' before ${describe()}")
            }
            result += call()
            separated = false
        }
    }

    private fun call(): Call {
        val position = here
        if (!startsName()) {
            if (peek() == '@') kotlinOnly(position, "an annotation")
            fail(position, "unexpected ${describe()}; a statement is a call, such as allow(\"...\") or pkg(\"...\") { }")
        }
        val quoted = peek() == '`'
        val name = name()
        if (!quoted && name in KOTLIN_KEYWORDS) kotlinOnly(position, "'$name'")
        // Kotlin starts the arguments on the line of the name; a block may start on a later line.
        while (peek() == ' ' || peek() == '\t') advance()
        val arguments = if (peek() == '(') arguments() else null
        val mark = Triple(offset, line, lineStart)
        skipTrivia()
        val block = if (peek() == '{') {
            block()
        } else {
            offset = mark.first
            line = mark.second
            lineStart = mark.third
            null
        }
        if (arguments == null && block == null) {
            while (peek() == ' ' || peek() == '\t') advance()
            if (peek() == '=' || peek() == '.') kotlinOnly(position, "'$name${peek()}'")
            fail(position, "'$name' stands alone; a call takes arguments or a block, as in $name(\"...\") or $name { }")
        }
        return Call(name, position, arguments, block)
    }

    private fun startsName(): Boolean = peek().let { it != null && (it.isLetter() || it == '_' || it == '`') }

    private fun name(): String {
        val start = here
        if (peek() == '`') {
            advance()
            val from = offset
            while (!atEnd && text[offset] != '`' && text[offset] != '\n' && text[offset] != '\r') advance()
            if (peek() != '`') fail(start, "missing '`' to end the name")
            return text.substring(from, offset).also { advance() }
        }
        val from = offset
        while (!atEnd && (text[offset].isLetterOrDigit() || text[offset] == '_')) advance()
        return text.substring(from, offset)
    }

    private fun arguments(): List<Argument> {
        val open = here
        advance()
        val arguments = mutableListOf<Argument>()
        while (true) {
            skipTrivia()
            if (peek() == ')') {
                advance()
                return arguments
            }
            if (atEnd || peek() == '}') fail(open, "missing ')' to end the arguments of the call")
            arguments += argument()
            skipTrivia()
            when (peek()) {
                ',' -> advance()
                ')' -> Unit
                null, '}' -> fail(open, "missing ')' to end the arguments of the call")
                '+', '.' -> kotlinOnly(here, "'${peek()}' after a string")
                else -> fail(here, "expected ',' or ')' before ${describe()}")
            }
        }
    }

    private fun argument(): Argument {
        val position = here
        var name: String? = null
        if (startsName()) {
            val word = name()
            skipTrivia()
            if (peek() != '=' || peek(1) == '=') kotlinOnly(position, "the name '$word' as an argument")
            advance()
            skipTrivia()
            name = word
        }
        if (peek() != '"') {
            val value = here
            when {
                startsName() || peek() == '{' || peek()?.isDigit() == true || peek() == '-' ->
                    fail(value, "expected a string in quotes instead of ${describe()}; the arguments of a .dsl file are strings, and anything else needs a byterails.kts")
                else -> fail(value, "expected a string in quotes instead of ${describe()}")
            }
        }
        return Argument(name, string(), position)
    }

    private fun string(): String {
        val start = here
        if (text.startsWith("\"\"\"", offset)) return rawString(start)
        advance()
        val value = StringBuilder()
        while (true) {
            val c = peek()
            when {
                c == null || c == '\n' || c == '\r' -> fail(start, "missing '\"' to end the string")
                c == '"' -> {
                    advance()
                    return value.toString()
                }
                c == '\\' -> value.append(escape())
                c == '$' -> value.append(dollar())
                else -> {
                    value.append(c)
                    advance()
                }
            }
        }
    }

    private fun rawString(start: Position): String {
        advance(3)
        val value = StringBuilder()
        while (true) {
            when {
                atEnd -> fail(start, "missing '\"\"\"' to end the string")
                text.startsWith("\"\"\"", offset) -> {
                    // Kotlin closes a raw string with the last three of a run of quotes: """a"""" is the string a"
                    while (peek(3) == '"') {
                        value.append('"')
                        advance()
                    }
                    advance(3)
                    return value.toString()
                }
                text[offset] == '$' -> value.append(dollar())
                else -> {
                    value.append(text[offset])
                    advance()
                }
            }
        }
    }

    /** A dollar is itself, as at the end of a regular expression, unless Kotlin would read a template there. */
    private fun dollar(): Char {
        val next = peek(1)
        if (next == '{' || (next != null && (next.isLetter() || next == '_' || next == '`'))) kotlinOnly(here, "a string template")
        advance()
        return '$'
    }

    private fun escape(): Char {
        val position = here
        val escaped = peek(1)
        val result = when (escaped) {
            't' -> '\t'
            'b' -> '\b'
            'n' -> '\n'
            'r' -> '\r'
            '\'', '"', '\\', '$' -> escaped
            'u' -> {
                val hex = text.substring(minOf(offset + 2, text.length), minOf(offset + 6, text.length))
                if (hex.length != 4 || hex.any { it !in '0'..'9' && it !in 'a'..'f' && it !in 'A'..'F' }) fail(position, "\\u takes four hexadecimal digits")
                advance(4)
                hex.toInt(16).toChar()
            }
            else -> fail(position, "'\\${escaped?.takeUnless { it == '\n' || it == '\r' } ?: ""}' is not an escape; write \\\\ for a backslash, or use a raw string between \"\"\"")
        }
        advance(2)
        return result
    }

    private fun block(): List<Call> {
        val open = here
        advance()
        val statements = statements(inBlock = true)
        if (peek() != '}') fail(open, "missing '}' to close this block")
        advance()
        return statements
    }

    /** What stands at the current offset, for a message. */
    private fun describe(): String {
        val c = peek() ?: return "the end of the file"
        return when {
            c == '"' -> "a string"
            c.isDigit() -> "the number '${word { it.isLetterOrDigit() || it == '.' || it == '_' }}'"
            c.isLetter() || c == '_' -> "'${word { it.isLetterOrDigit() || it == '_' }}'"
            else -> "'$c'"
        }
    }

    private fun word(part: (Char) -> Boolean): String {
        var end = offset
        while (end < text.length && part(text[end])) end++
        return text.substring(offset, end)
    }

    private companion object {
        /** What starts a Kotlin statement that is not a call. A name between backticks is never one of these. */
        val KOTLIN_KEYWORDS = setOf(
            "val", "var", "fun", "if", "else", "for", "while", "do", "when", "try", "return", "import", "package",
            "class", "object", "interface", "typealias", "throw", "private", "internal", "public", "const", "lateinit",
        )
    }
}
