package community.flock.byterails

import community.flock.byterails.declarative.DeclarativeRules
import community.flock.byterails.dsl.ByterailsBuilder
import community.flock.byterails.model.ConfigException
import community.flock.byterails.model.ConfigPhase
import community.flock.byterails.model.NamePattern
import community.flock.byterails.model.RuleKind
import community.flock.byterails.model.RuleSet
import community.flock.byterails.model.SourceLocation
import community.flock.byterails.rules.BaseRuleSet
import community.flock.byterails.rules.DefaultRuleSet
import community.flock.byterails.rules.PredefinedRuleSet
import community.flock.byterails.rules.RuleSetProvider
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A base rule set, a default rule set of slice packages only, and one that declares a package as well. */
class TestRuleSets : RuleSetProvider {
    override val ruleSets: List<PredefinedRuleSet> = listOf(Language, Layers, Layout)

    object Language : BaseRuleSet("language", "the test language", "the test language") {
        override fun ByterailsBuilder.rules() {
            allow("java.lang")
        }
    }

    object Layers : DefaultRuleSet("layers", "a domain in every slice", "the layers") {
        override fun ByterailsBuilder.rules() {
            slice { pkg("domain") { isolated() } }
        }
    }

    object Layout : DefaultRuleSet("layout", "a config package and a domain in every slice", "the layout") {
        override fun ByterailsBuilder.rules() {
            pkg("config")
            slice { pkg("domain") }
        }
    }
}

class DeclarativeRulesTest {

    private fun load(text: String): RuleSet = DeclarativeRules.load(text.trimIndent(), "byterails.dsl")

    private fun failure(text: String): ConfigException = assertFailsWith<ConfigException> { load(text) }

    private fun at(line: Int) = SourceLocation("byterails.dsl", line)

    @Test
    fun `a file ending in dsl is declarative, any other is a script`() {
        assertTrue(DeclarativeRules.isDeclarative("byterails.dsl"))
        assertTrue(DeclarativeRules.isDeclarative("orders.byterails.dsl"))
        assertTrue(!DeclarativeRules.isDeclarative("byterails.kts"))
        assertTrue(!DeclarativeRules.isDeclarative("byterails.dsl.kts"))
    }

    @Test
    fun `every keyword of a script is read, with the line it stands on`() {
        val ruleSet = load(
            """
            // The rules
            byterails {
                allow("kotlin")
                deny("java.sql") /* not here */
                exported("api")
                basePackage {
                    flat()
                    allowAnything()
                }
                pkg("com.acme.api")
                pkg("com.acme.domain") {
                    isolated()
                    allow("java.util")
                    deny("java.util.concurrent")
                    exclusive("java.time")
                    naming {
                        endsWith("Service"); startsWith("Order")
                        matches("[A-Z]\\w+Id$")
                        matches(""${'"'}\d+""${'"'})
                    }
                }
                slice {
                    exported("api")
                    allow("org.slf4j")
                    deny("java.io")
                    exclusive("org.jooq")
                    naming { endsWith("Slice") }
                    pkg("domain") { flat() }
                }
            }
            """,
        )
        assertTrue(ruleSet.problems.isEmpty(), ruleSet.problems.toString())
        assertEquals(listOf("allow(\"kotlin\")" to at(3), "deny(\"java.sql\")" to at(4)), ruleSet.rootRules.map { it.text to it.location })
        assertEquals(listOf("api" to at(5)), ruleSet.exported.map { it.prefix.name to it.location })

        val (base, api, domain) = ruleSet.packages
        assertEquals(at(6), base.location)
        assertTrue(base.flat)
        assertEquals(at(8), base.rules.single().location)
        assertEquals("com.acme.api" to at(10), api.name to api.location)
        assertTrue(domain.isolated)
        assertEquals(
            listOf(RuleKind.ALLOW to at(13), RuleKind.DENY to at(14), RuleKind.EXCLUSIVE to at(15)),
            domain.rules.map { it.kind to it.location },
        )
        assertEquals(at(16), domain.naming?.location)
        assertEquals(
            listOf("endsWith(\"Service\")", "startsWith(\"Order\")", "matches(\"[A-Z]\\w+Id$\")", "matches(\"\\d+\")"),
            domain.naming?.patterns?.map { it.text },
        )

        val slice = ruleSet.sliceTemplate!!
        assertEquals(at(22), slice.location)
        assertEquals(listOf("api"), slice.exported.map { it.name })
        assertEquals(listOf(RuleKind.ALLOW, RuleKind.DENY, RuleKind.EXCLUSIVE), slice.rules.map { it.kind })
        assertEquals(listOf(NamePattern.EndsWith("Slice")), slice.naming?.patterns)
        assertEquals("domain" to at(28), slice.packages.single().let { it.name to it.location })
    }

    @Test
    fun `it reads what Kotlin reads - named arguments, trailing commas, escapes, a block on the next line`() {
        val ruleSet = load(
            """
            byterails {
                pkg(name = "com.acme",)
                {
                    allow(
                        prefix = "java.\u0075til",
                    )
                    naming { `matches`(pattern = "Price\$") }
                }
            }
            """,
        )
        val pkg = ruleSet.packages.single()
        assertEquals("com.acme", pkg.name)
        assertEquals("allow(\"java.util\")", pkg.rules.single().text)
        assertEquals(at(4), pkg.rules.single().location)
        assertEquals("matches(\"Price$\")", pkg.naming?.patterns?.single()?.text)
    }

    @Test
    fun `what the DSL finds wrong travels in the rule set, as for a script`() {
        val ruleSet = load(
            """
            byterails {
                pkg("com.acme.") {
                    naming { }
                }
            }
            """,
        )
        assertEquals(
            listOf(
                "byterails.dsl:2: pkg(\"com.acme.\") must not start or end with a dot" to "    pkg(\"com.acme.\") {",
                "byterails.dsl:3: the naming block of pkg(\"com.acme.\") has no patterns; add endsWith, startsWith or matches" to "        naming { }",
            ),
            ruleSet.problems.map { it.toString() to it.sourceLine },
        )
    }

    @Test
    fun `a rule set is applied by its id, and its rules stand on that line`() {
        val ruleSet = load(
            """
            byterails {
                language()
                layout()
                slice {
                    layers()
                }
            }
            """,
        )
        assertEquals(listOf("java.lang" to at(2)), ruleSet.rootRules.map { it.prefix.name to it.location })
        assertEquals(listOf("base:language"), ruleSet.rootRules.map { it.group })
        assertEquals(listOf("config"), ruleSet.packages.map { it.name })
        assertEquals(listOf("default:layers" to at(5), "default:layout" to at(3)), ruleSet.sliceTemplate!!.packages.map { it.group to it.location })
    }

    @Test
    fun `in a slice block only a rule set of slice packages applies`() {
        val error = failure(
            """
            byterails {
                slice {
                    language()
                    layout()
                }
            }
            """,
        )
        assertEquals(
            listOf(
                "byterails.dsl:3:9: 'language' is not allowed in 'slice'. Allowed here: exported, allow, deny, exclusive, naming, pkg, layers",
                "byterails.dsl:4:9: 'layout' is not allowed in 'slice'. Allowed here: exported, allow, deny, exclusive, naming, pkg, layers",
            ),
            error.problems.map { it.toString() },
        )
    }

    @Test
    fun `Kotlin code is refused, with the way out`() {
        val way = "is Kotlin code, and a .dsl file holds calls with string arguments and blocks only; name the file byterails.kts to program in it"
        fun message(text: String): String = failure(text).also { assertEquals(ConfigPhase.COMPILE, it.phase) }.problems.single().toString()
        assertEquals("byterails.dsl:1:1: 'val' $way", message("val shared = \"org.slf4j\"\nbyterails { }"))
        assertEquals("byterails.dsl:2:5: 'for' $way", message("byterails {\n    for (name in names) allow(name)\n}"))
        assertEquals("byterails.dsl:1:19: the name 'shared' as an argument $way", message("byterails { allow(shared) }"))
        assertEquals("byterails.dsl:1:24: a string template $way", message("byterails { allow(\"com.\$company\") }"))
        assertEquals("byterails.dsl:1:19: 'Level.STRICT' as an argument $way", message("byterails { allow(Level.STRICT) }"))
        assertEquals("byterails.dsl:1:13: 'System.exit(0)' $way", message("byterails { System.exit(0) }"))
        // One error for a line of Kotlin code, and not the syntax errors of the same line with it
        assertEquals("byterails.dsl:1:1: 'import' $way", message("import java.util.List\nbyterails { }"))
        assertEquals("byterails.dsl:1:29: '.' after a call $way", message("byterails { listOf(\"a\", \"b\").forEach { allow(it) } }"))
        assertEquals(
            "byterails.dsl:1:19: expected a string in quotes instead of the number '3'; the arguments of a .dsl file are strings, and anything else needs a byterails.kts",
            message("byterails { allow(3) }"),
        )
    }

    @Test
    fun `a syntax error names the line and the column and shows the source line`() {
        val error = failure(
            """
            byterails {
                pkg("com.acme.domain") {
                    allow("java.util"
                }
            }
            """,
        )
        assertEquals(
            listOf(
                "byterails: byterails.dsl does not compile",
                "  byterails.dsl:3:15: missing ')' to end the arguments of the call",
                "      allow(\"java.util\"",
                "            ^",
            ),
            error.message!!.lines(),
        )
        fun message(text: String): String = failure(text).problems.single().toString()
        assertEquals("byterails.dsl:1:11: missing '}' to close this block", message("byterails {\n    allow(\"kotlin\")\n"))
        assertEquals("byterails.dsl:2:11: missing '\"' to end the string", message("byterails {\n    allow(\"kotlin)\n}"))
        assertEquals("byterails.dsl:3:1: unexpected '}': there is no '{' that it closes", message("byterails {\n}\n}"))
        assertEquals("byterails.dsl:1:29: expected a line break or ';' before 'deny'", message("byterails { allow(\"kotlin\") deny(\"java.sql\") }"))
        assertEquals(
            "byterails.dsl:3:9: 'isolated' stands alone; a call takes arguments or a block, as in isolated(\"...\") or isolated { }",
            message("byterails {\n    pkg(\"a\") {\n        isolated\n    }\n}"),
        )
        assertEquals("byterails.dsl:1:20: \\u takes four hexadecimal digits", message("byterails { allow(\"\\u12\") }"))
        assertEquals("byterails.dsl:2:1: missing '*/' to end the comment", message("byterails { }\n/* open /* nested */\nbyterails { }"))
        assertEquals("byterails.dsl:2:5: expected a keyword. Allowed here: allow, deny, pkg, basePackage, exported, slice, language, layers, layout", message("byterails {\n    \"kotlin\"\n}"))
        assertEquals("byterails.dsl:1:20: '\\d' is not an escape; write \\\\ for a backslash, or use a raw string between \"\"\"", message("byterails { allow(\"\\d\") }"))
    }

    @Test
    fun `every syntax error is reported in one run, as the parser of dsl-lang words it`() {
        val error = failure("byterails {\n    allow(\"com.\" + \"acme\")\n    deny(\"java.sql\"\n}")
        assertEquals(ConfigPhase.COMPILE, error.phase)
        assertEquals(
            listOf(
                "byterails.dsl:2:18: expected ',' or ')' before '+'",
                "byterails.dsl:2:18: unexpected '+' in the arguments",
                "byterails.dsl:3:10: missing ')' to end the arguments of the call",
            ),
            error.problems.map { it.toString() },
        )
    }

    @Test
    fun `a byte order mark and a closed nested comment are not part of the rules`() {
        val ruleSet = load("\uFEFFbyterails { allow(\"kotlin\") }\n/* closed /* nested */ */")
        assertEquals(listOf("allow(\"kotlin\")"), ruleSet.rootRules.map { it.text })
        assertEquals(at(1), ruleSet.rootRules.single().location)
    }

    @Test
    fun `a call that is no keyword where it stands is reported as the schema checker of dsl-lang words it, all of them in one run`() {
        val error = failure(
            """
            allow("kotlin")
            byterails {
                alow("kotlin")
                exclusive("org.jooq")
                println("hello")
                pkg("a") {
                    pkg("b")
                    flat { }
                    allow("x", "y")
                    allow(name = "x")
                    naming { endsWith("A") { } }
                }
                slice("orders") { }
            }
            """,
        )
        assertEquals(ConfigPhase.COMPILE, error.phase)
        assertEquals(
            listOf(
                "byterails.dsl:1:1: 'allow' is not allowed at the top of the file. Allowed here: byterails",
                "byterails.dsl:3:5: unknown keyword 'alow'. Allowed here: allow, deny, pkg, basePackage, exported, slice, language, layers, layout",
                "byterails.dsl:4:5: 'exclusive' is not allowed in 'byterails'. Allowed here: allow, deny, pkg, basePackage, exported, slice, language, layers, layout",
                "byterails.dsl:5:5: unknown keyword 'println'. Allowed here: allow, deny, pkg, basePackage, exported, slice, language, layers, layout",
                "byterails.dsl:7:9: 'pkg' is not allowed in 'pkg'. Allowed here: allow, deny, exclusive, allowAnything, isolated, flat, naming",
                "byterails.dsl:8:14: 'flat' does not take a block",
                "byterails.dsl:9:9: allow takes one string, as in allow(\"...\"); write a line for each",
                "byterails.dsl:10:15: allow has no parameter 'name'; its string is named 'prefix'",
                "byterails.dsl:11:32: 'endsWith' does not take a block",
                "byterails.dsl:13:5: slice takes a block and no arguments; write slice { }",
            ),
            error.problems.map { it.toString() },
        )
    }

    @Test
    fun `a file holds byterails once`() {
        assertEquals(
            "byterails: 1 problem in the rules\n  the rules file byterails.dsl never calls byterails { }; wrap the rules in byterails { ... }",
            failure("// nothing yet\n").message,
        )
        val twice = failure("byterails { }\nbyterails { }").problems.single()
        assertEquals("byterails.dsl:2: byterails { } appears twice; a rules file calls it once", twice.toString())
        assertNull(twice.column)
    }

    @Test
    fun `the schema is the keywords of the file, each with what stands in its block`() {
        val schema = DeclarativeRules.schema()
        val lines = schema.lines()
        assertEquals("  \"root\": [\"byterails\"],", lines[1])
        assertTrue("""    "byterails": { "block": ["allow", "deny", "pkg", "basePackage", "exported", "slice", "language", "layers", "layout"], "description": """ in schema, schema)
        assertTrue(""", "arguments": [{ "name": "prefix", "type": "string" }] }""" in lines.single { it.startsWith("""    "allow": """) }, schema)
        assertTrue(""", "arguments": [{ "name": "name", "type": "string" }] }""" in lines.single { it.startsWith("""    "pkg": """) }, schema)
        // A base rule set and a set that declares a package are not for slice { }
        assertTrue("""    "slice": { "block": ["exported", "allow", "deny", "exclusive", "naming", "pkg", "layers"], "description": """ in schema, schema)
        assertTrue("""    "flat": { "description": "The package itself only, without its sub-packages.", "arguments": [] }""" in schema, schema)
        assertTrue("""    "layers": { "description": "The default rule set layers: a domain in every slice", "arguments": [] }""" in schema, schema)
        // Without rule sets it is the keywords alone
        assertTrue("""    "slice": { "block": ["exported", "allow", "deny", "exclusive", "naming", "pkg"], "description": """ in DeclarativeRules.schema(emptyList()))
    }

    @Test
    fun `the schema names the arguments as the file is read with them`() {
        val schema = DeclarativeRules.schema()
        val arguments = Regex("""^    "(\w+)": \{.*"arguments": \[(.*)] }""", RegexOption.MULTILINE).findAll(schema).associate { match ->
            match.groupValues[1] to Regex(""""name": "(\w+)"""").findAll(match.groupValues[2]).map { it.groupValues[1] }.toList()
        }
        assertEquals(18, arguments.size)
        val around = mapOf(
            "pkg" to "byterails { pkg(\"a\") { %s } }",
            "slice" to "byterails { slice { %s } }",
            "naming" to "byterails { pkg(\"a\") { naming { %s } } }",
        )
        val strings = arguments.filterValues { it.isNotEmpty() }
        assertEquals(setOf("allow", "deny", "exclusive", "exported", "pkg", "endsWith", "startsWith", "matches"), strings.keys)
        for ((keyword, names) in strings) {
            val text = when (keyword) {
                "exported", "pkg" -> around.getValue("slice")
                "endsWith", "startsWith", "matches" -> around.getValue("naming")
                else -> around.getValue("pkg")
            }
            val value = if (text == around.getValue("naming")) "Abc" else "abc"
            // The name of the schema is the one the reader takes, and it takes no other
            load(text.format("$keyword(${names.single()} = \"$value\")"))
            assertTrue("has no parameter 'other'" in failure(text.format("$keyword(other = \"$value\")")).problems.single().message)
        }
    }

    @Test
    fun `the schema allows in a block what the file is read with there, and nothing else`() {
        val schema = DeclarativeRules.schema()
        val blocks = Regex(""""(\w+)": \{ "block": \[(.*?)]""").findAll(schema).associate { match ->
            match.groupValues[1] to match.groupValues[2].split(", ").map { it.trim('"') }
        }
        val keywords = Regex("""^    "(\w+)": \{""", RegexOption.MULTILINE).findAll(schema).map { it.groupValues[1] }.toList()
        val around = mapOf(
            "byterails" to "byterails { %s }",
            "slice" to "byterails { slice { %s } }",
            "pkg" to "byterails { pkg(\"a\") { %s } }",
            "basePackage" to "byterails { basePackage { %s } }",
            "naming" to "byterails { pkg(\"a\") { naming { %s } } }",
        )
        assertEquals(around.keys, blocks.keys)
        assertEquals(18, keywords.size)
        val refusals = listOf("unknown keyword", "is not allowed in")
        for ((block, text) in around) {
            for (keyword in keywords - "byterails") {
                val problems = try {
                    DeclarativeRules.load(text.format("$keyword()"), "byterails.dsl")
                    emptyList()
                } catch (e: ConfigException) {
                    e.problems.map { it.message }
                }
                val refused = problems.any { problem -> refusals.any { it in problem } }
                assertEquals(keyword !in blocks.getValue(block), refused, "$keyword in $block: $problems")
            }
        }
    }
}
