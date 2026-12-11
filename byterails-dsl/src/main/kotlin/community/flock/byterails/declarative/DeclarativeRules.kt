package community.flock.byterails.declarative

import community.flock.byterails.dsl.ByterailsBuilder
import community.flock.byterails.dsl.NamingBuilder
import community.flock.byterails.dsl.PackageBuilder
import community.flock.byterails.dsl.SliceBuilder
import community.flock.byterails.model.ConfigException
import community.flock.byterails.model.ConfigPhase
import community.flock.byterails.model.ConfigProblem
import community.flock.byterails.model.RuleSet
import community.flock.byterails.model.Severity
import community.flock.byterails.model.SourceLocation
import community.flock.byterails.rules.BaseRuleSet
import community.flock.byterails.rules.PredefinedRuleSet
import community.flock.dsl.language.Dsl
import community.flock.dsl.language.DslBlock
import community.flock.dsl.language.DslCall
import community.flock.dsl.language.DslFile
import community.flock.dsl.language.DslName
import community.flock.dsl.language.DslNumber
import community.flock.dsl.language.DslPosition
import community.flock.dsl.language.DslQualified
import community.flock.dsl.language.DslString
import community.flock.dsl.language.DslValue
import community.flock.dsl.language.schema.Keyword
import community.flock.dsl.language.schema.Parameter
import community.flock.dsl.language.schema.Schema

/**
 * The declarative rules file, `byterails.dsl`: the language of `byterails.kts` without the
 * programming. It holds the same `byterails { }` block with the same keywords, and is read rather
 * than compiled and run, so it needs no Kotlin compiler, cannot do anything but declare rules, and
 * any editor with the language server of flock-community/dsl-lang highlights and checks it.
 *
 * The file is parsed by the library of that language server, `community.flock.dsl:dsl-lang`, so it
 * is read here exactly as the editor reads it. It checks the file against the [schema] as well, the
 * one the editor has: a call that is no keyword, or that stands in a block where it does not belong,
 * is an error of the library, in the words of the editor. What a keyword takes between its
 * parentheses is in the schema too, for the editor to check and complete. It is checked here, which
 * says the same of it and adds the way out for what is Kotlin code. The parser reads any DSL in the syntax of
 * Kotlin, so it takes more than rules are made of: what is left of that is Kotlin code, and reported
 * as such, since a file that needs it is a `byterails.kts`.
 *
 * A file that is valid here is a valid `byterails.kts` with the same meaning. A base or default rule
 * set is applied by its id, `kotlin()`, which is the keyword the shipped sets have in a script too.
 */
object DeclarativeRules {

    /** What a declarative rules file ends in; any other rules file is a Kotlin script. */
    const val EXTENSION = ".dsl"

    fun isDeclarative(fileName: String): Boolean = fileName.endsWith(EXTENSION, ignoreCase = true)

    /**
     * @param text the content of the file.
     * @param fileName how the file is named in locations and messages.
     * @return the rule set, with what the DSL found wrong under [RuleSet.problems], as for a script.
     * @throws ConfigException when the file cannot be read as rules: a syntax error, Kotlin code, a
     *   keyword that does not exist where it stands or the wrong arguments for one, all with the line
     *   and the column; and when it never holds `byterails { }`, or holds it twice.
     */
    fun load(text: String, fileName: String): RuleSet {
        // A byte order mark is not part of the text, and Kotlin skips it too
        val content = text.removePrefix("\uFEFF")
        val lines = content.lines()
        fun problem(position: DslPosition, message: String) =
            ConfigProblem(Severity.ERROR, message, SourceLocation(fileName, position.line), position.column, lines.getOrNull(position.line - 1))

        val file = Dsl.parse(content, keywords(PredefinedRuleSet.all))
        val unreadable = unreadable(file)
        if (unreadable.isNotEmpty()) throw ConfigException(unreadable.map { (position, message) -> problem(position, message) }, ConfigPhase.COMPILE)

        // What the schema does not allow, and what the keywords it does allow do not take: all of it in one run.
        // The arguments are checked by the reader, which knows what of them is Kotlin code.
        val misplaced = file.problems.filterNot { it.isSyntax || it.code in ARGUMENT_PROBLEMS }.map { it.range.start to it.message.replaceFirstChar(Char::lowercase) }
        val reader = Reader(fileName, ::problem, misplaced.map { it.first.offset }.toSet())
        val roots = reader.calls(file.statements).filter { it.name == ROOT }
        val ruleSets = roots.mapNotNull { root ->
            if (!reader.blockOnly(root)) return@mapNotNull null
            reader.at(root) { ByterailsBuilder().apply { reader.byterails(this, root) }.build() }
        }
        val errors = (misplaced.map { (position, message) -> problem(position, message) } + reader.errors)
            .sortedWith(compareBy<ConfigProblem> { it.location?.line }.thenBy { it.column })
        if (errors.isNotEmpty()) throw ConfigException(errors, ConfigPhase.COMPILE)
        if (roots.isEmpty()) throw ConfigException("the rules file $fileName never calls byterails { }; wrap the rules in byterails { ... }")
        if (roots.size > 1) {
            val second = roots[1].range.start
            throw ConfigException(listOf(problem(second, "byterails { } appears twice; a rules file calls it once").copy(column = null)))
        }
        val ruleSet = ruleSets.single()
        return ruleSet.copy(problems = ruleSet.problems.map { it.withSource(lines, fileName) })
    }

    /**
     * What keeps a file from being read at all, in the order of the file: the syntax errors the parser
     * found, and the statements that are Kotlin code. A line of Kotlin code is one error, without the
     * syntax errors the parser has for the same line, which only say the same less clearly.
     */
    private fun unreadable(file: DslFile): List<Pair<DslPosition, String>> {
        val kotlin = mutableListOf<Pair<DslPosition, String>>()
        fun visit(statements: List<DslValue>) {
            for (statement in statements) {
                when (statement) {
                    is DslName -> if (statement.isKotlinKeyword()) kotlin += statement.range.start to kotlinOnly("'${statement.name}'")
                    is DslCall -> {
                        if (statement.isKotlinKeyword()) kotlin += statement.range.start to kotlinOnly("'${statement.name}'")
                        visit(statement.statements)
                    }
                    is DslQualified -> kotlin += when (val receiver = statement.receiver) {
                        is DslName, is DslQualified -> statement.range.start to kotlinOnly("'${statement.source.lineSequence().first()}'")
                        else -> receiver.range.end to kotlinOnly("'.' after ${describe(receiver)}")
                    }
                    is DslBlock -> visit(statement.statements)
                    else -> Unit
                }
            }
        }
        visit(file.statements)
        val perLine = kotlin.distinctBy { it.first.line }
        val lines = perLine.map { it.first.line }.toSet()
        val syntax = file.problems.filter { it.isSyntax && it.range.start.line !in lines }.map { it.range.start to it.message.replaceFirstChar(Char::lowercase) }
        return (perLine + syntax + listOfNotNull(openComment(file))).sortedBy { it.first.offset }
    }

    /** A name between backticks is never a keyword of Kotlin. */
    private fun DslValue.isKotlinKeyword(): Boolean = !source.startsWith("`") && source.takeWhile { it.isLetter() } in KOTLIN_KEYWORDS

    /**
     * A block comment that is never closed runs to the end of the file, and takes the rules after it
     * along. The parser has no problem for it, and Kotlin does. Its block comments nest.
     */
    private fun openComment(file: DslFile): Pair<DslPosition, String>? {
        val last = file.comments.lastOrNull()?.takeIf { it.block && it.range.end.offset == file.text.length } ?: return null
        var depth = 0
        var index = 0
        while (index < last.source.length - 1) {
            when (last.source.substring(index, index + 2)) {
                "/*" -> depth++
                "*/" -> depth--
                else -> {
                    index++
                    continue
                }
            }
            index += 2
        }
        return if (depth > 0) last.range.start to "missing '*/' to end the comment" else null
    }

    private fun ConfigProblem.withSource(lines: List<String>, file: String): ConfigProblem {
        val location = location
        return if (sourceLine != null || location == null || location.file != file) this else copy(sourceLine = lines.getOrNull(location.line - 1))
    }

    /** The name of the schema, after the rules file it is for: the schema of `byterails.dsl` is `byterails.json`. */
    const val SCHEMA_FILE = "byterails.json"

    /**
     * The keywords of a declarative rules file and where each of them stands, as a schema of the
     * language server of flock-community/dsl-lang, which checks and completes a `byterails.dsl` with
     * it. The plugins write it as `build/dsl/byterails.json` and `target/dsl/byterails.json`, where the
     * server looks for it.
     *
     * It is made from what [load] reads, so the two cannot differ. A keyword of a schema means the same
     * wherever it stands, so `pkg` takes its block in `slice { }` as it does in `byterails { }`. Every
     * keyword has its `arguments`: the one string it takes by its name, or none.
     *
     * @param ruleSets the base and default rule sets a rules file can apply by their id; those on the classpath when not given.
     */
    @JvmStatic
    @JvmOverloads
    fun schema(ruleSets: List<PredefinedRuleSet> = PredefinedRuleSet.all): String {
        val schema = keywords(ruleSets)
        fun string(text: String) = buildString {
            append('"')
            text.forEach { c ->
                when {
                    c == '"' || c == '\\' -> append('\\').append(c)
                    c == '\n' -> append("\\n")
                    c < ' ' -> append("\\u").append(c.code.toString(16).padStart(4, '0'))
                    else -> append(c)
                }
            }
            append('"')
        }
        fun list(names: List<String>) = names.joinToString(", ", "[", "]") { string(it) }
        fun arguments(parameters: List<Parameter>) =
            parameters.joinToString(", ", "[", "]") { "{ \"name\": ${string(it.name)}, \"type\": ${string(it.type)} }" }
        val keywords = schema.keywords.values.joinToString(",\n") { keyword ->
            val fields = listOfNotNull(
                keyword.block?.let { "\"block\": ${list(it)}" },
                keyword.description?.let { "\"description\": ${string(it)}" },
                keyword.arguments?.let { "\"arguments\": ${arguments(it)}" },
            )
            "    ${string(keyword.name)}: {${if (fields.isEmpty()) "" else fields.joinToString(", ", " ", " ")}}"
        }
        return "{\n  \"root\": ${list(schema.root)},\n  \"keywords\": {\n$keywords\n  }\n}\n"
    }

    /**
     * The schema itself: what [load] has the library check a file against, and what [schema] writes
     * for the editor.
     */
    private fun keywords(ruleSets: List<PredefinedRuleSet>): Schema {
        val sets = ruleSets.filter { set -> Scope.entries.none { set.id in it.keywords } }.associateBy { it.id }
        // SliceBuilder.include takes the slice packages of a set and nothing else of it, so slice { } takes a set with those alone.
        val inSlice = sets.values.filter { set -> set !is BaseRuleSet && set.build().let { it.rootRules.isEmpty() && it.packages.isEmpty() } }.map { it.id }
        val setsIn = mapOf(Scope.BYTERAILS to sets.keys.toList(), Scope.SLICE to inSlice)
        val names = (Scope.entries.flatMap { it.keywords } + sets.keys).distinct()
        return Schema(
            Scope.FILE.keywords,
            names.map { name ->
                Keyword(
                    name,
                    BLOCKS[name]?.let { scope -> scope.keywords + setsIn[scope].orEmpty() },
                    DESCRIPTIONS[name] ?: sets[name]?.let { "The ${it.kind} $name: ${it.description}" },
                    listOfNotNull(STRINGS[name]?.let { Parameter(it, Keyword.STRING) }),
                )
            },
        )
    }

    private const val ROOT = "byterails"

    /** What starts a Kotlin statement that is not a call. */
    private val KOTLIN_KEYWORDS = setOf(
        "val", "var", "fun", "if", "else", "for", "while", "do", "when", "try", "return", "import", "package",
        "class", "object", "interface", "typealias", "throw", "private", "internal", "public", "const", "lateinit",
    )

    /** The keywords that take a block, each with what stands in it. */
    private val BLOCKS = mapOf(
        "byterails" to Scope.BYTERAILS,
        "slice" to Scope.SLICE,
        "pkg" to Scope.PACKAGE,
        "basePackage" to Scope.PACKAGE,
        "naming" to Scope.NAMING,
    )

    /** The keywords that take a string, each with the name of that argument. Any other keyword takes no arguments. */
    internal val STRINGS = mapOf(
        "allow" to "prefix",
        "deny" to "prefix",
        "exclusive" to "prefix",
        "exported" to "name",
        "pkg" to "name",
        "endsWith" to "suffix",
        "startsWith" to "prefix",
        "matches" to "pattern",
    )

    /** What the library has to say of the arguments of a keyword, by the code of the problem. */
    private val ARGUMENT_PROBLEMS = setOf("missing-argument", "unexpected-argument", "unknown-argument", "repeated-argument", "invalid-argument")

    /** What an editor shows with a keyword as it completes it. */
    private val DESCRIPTIONS = mapOf(
        "byterails" to "The rules of the project: the packages that may exist and what each of them may reference.",
        "allow" to "Permits references to anything under a prefix: allow(\"org.slf4j\").",
        "deny" to "Forbids references to anything under a prefix. Deny always wins over allow.",
        "pkg" to "Declares that a package and its sub-packages may exist, with their own rules: pkg(\"domain\") { }. A name that ends in a class, pkg(\"Application\") { }, gives that class, its nested classes and its Kotlin file class rules of their own.",
        "basePackage" to "Declares the base package itself, the package every declaration is relative to.",
        "exported" to "A package that every other module, or every other slice, may reference: exported(\"api\").",
        "slice" to "The structure every slice of the application has.",
        "exclusive" to "Permits a prefix here and forbids it in every package outside this subtree.",
        "allowAnything" to "Permits references to anything at all, short of what the root block denies and what another package owns.",
        "isolated" to "Inherits nothing: not the root block, not enclosing declarations.",
        "flat" to "The package itself only, without its sub-packages.",
        "naming" to "Constrains the simple names of the classes. A class passes when one pattern matches.",
        "endsWith" to "A class name that ends with a suffix: endsWith(\"Controller\").",
        "startsWith" to "A class name that starts with a prefix: startsWith(\"Abstract\").",
        "matches" to "A class name that matches a regular expression: matches(\"[A-Z].*Port\").",
    )
}

/** Where a call stands, which decides the keywords it can be. */
private enum class Scope(val keywords: List<String>) {
    FILE(listOf("byterails")),
    BYTERAILS(listOf("allow", "deny", "pkg", "basePackage", "exported", "slice")),
    SLICE(listOf("exported", "allow", "deny", "exclusive", "naming", "pkg")),
    PACKAGE(listOf("allow", "deny", "exclusive", "allowAnything", "isolated", "flat", "naming")),
    NAMING(listOf("endsWith", "startsWith", "matches")),
}

/** For what Kotlin would take and a declarative file does not. */
private fun kotlinOnly(what: String): String =
    "$what is Kotlin code, and a .dsl file holds calls with string arguments and blocks only; name the file byterails.kts to program in it"

/** What [value] is, for a message. */
private fun describe(value: DslValue): String = when (value) {
    is DslString -> "a string"
    is DslNumber -> "the number '${value.source}'"
    is DslCall -> "a call"
    is DslBlock -> "'{'"
    else -> "'${value.source.lineSequence().first()}'"
}

/**
 * Turns the calls of a file into calls on the builders a script would use, each with the line it
 * stands on as its location, so a rule set read from a `.dsl` file is the one the same text builds
 * as a script.
 *
 * The file is checked against the schema before it comes here, so a call that is no keyword where
 * it stands, and a block after a keyword that takes none, have their error already: those are
 * passed over. What is checked here is the arguments of a keyword, and what of them is Kotlin code.
 *
 * @param misplaced the offsets of the statements the schema does not allow.
 */
private class Reader(private val fileName: String, private val problem: (DslPosition, String) -> ConfigProblem, private val misplaced: Set<Int>) {

    val errors = mutableListOf<ConfigProblem>()

    fun <T> at(call: DslCall, block: () -> T): T = SourceLocation.at(SourceLocation(fileName, call.range.start.line), block)

    /**
     * The statements that are calls of a keyword. A keyword without parentheses or a block is a call
     * to the parser and a keyword to the schema, and in Kotlin a name that calls nothing: an error here.
     */
    fun calls(statements: List<DslValue>): List<DslCall> = statements.mapNotNull { statement ->
        when {
            // Not a keyword, or not one for this block: the schema does not allow it
            statement !is DslCall || statement.range.start.offset in misplaced -> null
            statement.block == null && !statement.source.endsWith(")") -> null.also {
                val name = statement.name
                error(statement, "'$name' stands alone; a call takes arguments or a block, as in $name(\"...\") or $name { }")
            }
            else -> statement
        }
    }

    fun byterails(builder: ByterailsBuilder, block: DslCall) = calls(block.statements).forEach { call ->
        at(call) {
            when (call.name) {
                "allow" -> string(call)?.let { builder.allow(it) }
                "deny" -> string(call)?.let { builder.deny(it) }
                "exported" -> string(call)?.let { builder.exported(it) }
                "pkg" -> string(call, block = true)?.let { name -> builder.pkg(name) { pkg(this, call) } }
                "basePackage" -> if (noArguments(call)) builder.basePackage { pkg(this, call) }
                "slice" -> if (blockOnly(call)) builder.slice { slice(this, call) }
                else -> ruleSet(call)?.let { builder.include(it.build()) }
            }
        }
    }

    private fun slice(builder: SliceBuilder, block: DslCall) = calls(block.statements).forEach { call ->
        at(call) {
            when (call.name) {
                "exported" -> string(call)?.let { builder.exported(it) }
                "allow" -> string(call)?.let { builder.allow(it) }
                "deny" -> string(call)?.let { builder.deny(it) }
                "exclusive" -> string(call)?.let { builder.exclusive(it) }
                "naming" -> if (blockOnly(call)) builder.naming { naming(this, call) }
                "pkg" -> string(call, block = true)?.let { name -> builder.pkg(name) { pkg(this, call) } }
                else -> ruleSet(call)?.let { builder.include(it.build()) }
            }
        }
    }

    private fun pkg(builder: PackageBuilder, block: DslCall) = calls(block.statements).forEach { call ->
        at(call) {
            when (call.name) {
                "allow" -> string(call)?.let { builder.allow(it) }
                "deny" -> string(call)?.let { builder.deny(it) }
                "exclusive" -> string(call)?.let { builder.exclusive(it) }
                "allowAnything" -> if (flag(call)) builder.allowAnything()
                "isolated" -> if (flag(call)) builder.isolated()
                "flat" -> if (flag(call)) builder.flat()
                "naming" -> if (blockOnly(call)) builder.naming { naming(this, call) }
            }
        }
    }

    private fun naming(builder: NamingBuilder, block: DslCall) = calls(block.statements).forEach { call ->
        at(call) {
            when (call.name) {
                "endsWith" -> string(call)?.let { builder.endsWith(it) }
                "startsWith" -> string(call)?.let { builder.startsWith(it) }
                "matches" -> string(call)?.let { builder.matches(it) }
            }
        }
    }

    private fun error(value: DslValue, message: String) = error(value.range.start, message)

    private fun error(position: DslPosition, message: String) {
        errors += problem(position, message)
    }

    /** The one string a keyword takes, by position or by the name the schema has for it; null with an error when the call is something else. */
    private fun string(call: DslCall, block: Boolean = false): String? {
        val parameter = DeclarativeRules.STRINGS.getValue(call.name)
        val shape = "${call.name}(\"...\")"
        val argument = call.arguments.singleOrNull()
        return when {
            argument == null -> null.also { error(call, "${call.name} takes one string, as in $shape" + if (call.arguments.size > 1) "; write a line for each" else "") }
            argument.name != null && argument.name != parameter ->
                null.also { error(argument.range.start, "${call.name} has no parameter '${argument.name}'; its string is named '$parameter'") }
            // The schema has no block for it, so the library has the error
            call.block != null && !block -> null
            else -> text(argument.value)
        }
    }

    /** The text of an argument that is a string; null with an error for any other value, which the parser takes as well. */
    private fun text(value: DslValue): String? = when (value) {
        is DslString -> value.value.takeIf { asInKotlin(value) }
        is DslName -> null.also { error(value, kotlinOnly("the name '${value.name}' as an argument")) }
        is DslCall, is DslQualified, is DslBlock -> null.also { error(value, kotlinOnly("${describe(value)} as an argument")) }
        else -> null.also {
            error(value, "expected a string in quotes instead of ${describe(value)}; the arguments of a .dsl file are strings, and anything else needs a byterails.kts")
        }
    }

    /**
     * Whether a string is in a script what it is here. The parser gives a template as it is written,
     * where Kotlin fills it in, and an escape that Kotlin does not have as it is written, where Kotlin
     * does not compile: both are an error.
     */
    private fun asInKotlin(string: DslString): Boolean {
        val source = string.source
        var index = 0
        while (index < source.length) {
            val next = source.getOrNull(index + 1)
            when (source[index]) {
                '$' -> if (next == '{' || next == '`' || next == '_' || next?.isLetter() == true) {
                    error(within(string, index), kotlinOnly("a string template"))
                    return false
                }
                '\\' -> if (!string.raw) {
                    val message = when (next) {
                        't', 'b', 'n', 'r', '\'', '"', '\\', '$' -> null
                        'u' -> "\\u takes four hexadecimal digits".takeUnless { HEX.matchesAt(source, index + 2) }
                        else -> "'\\$next' is not an escape; write \\\\ for a backslash, or use a raw string between \"\"\""
                    }
                    if (message != null) {
                        error(within(string, index), message)
                        return false
                    }
                    index++
                }
            }
            index++
        }
        return true
    }

    /** The place of the character at [index] of the source of [string], which a raw string can have on a later line. */
    private fun within(string: DslString, index: Int): DslPosition {
        val start = string.range.start
        val before = string.source.substring(0, index)
        val lineBreak = before.lastIndexOf('\n')
        return DslPosition(start.offset + index, start.line + before.count { it == '\n' }, if (lineBreak < 0) start.column + index else index - lineBreak)
    }

    /** `flat()`: nothing between the parentheses. A block after it is an error of the schema, which has none for it. */
    private fun flag(call: DslCall): Boolean {
        if (call.arguments.isNotEmpty()) error(call, "${call.name} takes no arguments; write ${call.name}()")
        return call.arguments.isEmpty() && call.block == null
    }

    /** `basePackage { }` or `basePackage()`. */
    private fun noArguments(call: DslCall): Boolean =
        call.arguments.isEmpty().also { if (!it) error(call, "${call.name} takes no arguments; write ${call.name} { }") }

    /** `slice { }`: a block, and nothing between parentheses. */
    fun blockOnly(call: DslCall): Boolean =
        (call.arguments.isEmpty() && call.block != null).also { if (!it) error(call, "${call.name} takes a block and no arguments; write ${call.name} { }") }

    /** The base or default rule set [call] applies by its id. The schema has a keyword for each of them. */
    private fun ruleSet(call: DslCall): PredefinedRuleSet? = PredefinedRuleSet.all.firstOrNull { it.id == call.name }?.takeIf { flag(call) }

    private companion object {
        val HEX = Regex("[0-9a-fA-F]{4}")
    }
}
