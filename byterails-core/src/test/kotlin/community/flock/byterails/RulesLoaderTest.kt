package community.flock.byterails

import community.flock.byterails.model.ConfigException
import community.flock.byterails.model.ConfigPhase
import community.flock.byterails.model.SourceLocation
import community.flock.byterails.script.RulesLoader
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** The two kinds of rules file: `byterails.kts`, a Kotlin script, and `byterails.dsl`, the same language read as it stands. */
class RulesLoaderTest {

    private val dir: File = Files.createTempDirectory("byterails-rules").toFile()

    private fun file(name: String, text: String): File = File(dir, name).apply { writeText(text) }

    private val rules = """
        byterails {
            allow("java.lang")
            basePackage { flat() }
            pkg("com.acme.domain") {
                isolated()
                naming { endsWith("Service"); matches("[A-Z]\\w+Id$") }
            }
            pkg("com.acme.infra") {
                allow("com.acme.domain")
                exclusive("java.util")
                allowAnything()
            }
            slice {
                exported("api")
                pkg("api")
            }
        }
    """.trimIndent()

    @Test
    fun `the same text is the same rule set as a script and as a declarative file, line for line`() {
        val script = RulesLoader.load(file("byterails.kts", rules), displayName = "rules")
        val declarative = RulesLoader.load(file("byterails.dsl", rules), displayName = "rules")
        assertEquals(script, declarative)
        assertEquals(SourceLocation("rules", 9), declarative.packages.last().rules.first().location)
    }

    @Test
    fun `the rules of this repository read the same as a declarative file`() {
        val own = generateSequence(File("").absoluteFile) { it.parentFile }.map { File(it, "byterails.kts") }.first { it.isFile }
        val script = RulesLoader.load(own, displayName = "rules")
        val declarative = RulesLoader.load(file("byterails.dsl", own.readText()), displayName = "rules")
        assertTrue(script.packages.size > 5)
        assertEquals(script, declarative)
    }

    @Test
    fun `a declarative file is validated like a script, with the line of the file`() {
        val file = file(
            "byterails.dsl",
            """
            byterails {
                deny("java.util")
                pkg("com.acme.domain") {
                    allow("java.util.concurrent")
                }
            }
            """.trimIndent(),
        )
        val error = assertFailsWith<ConfigException> { Byterails.load(file) }
        assertEquals(ConfigPhase.RULES, error.phase)
        assertEquals(
            listOf(
                "byterails: 1 problem in byterails.dsl",
                "  byterails.dsl:4: allow(\"java.util.concurrent\") in pkg(\"com.acme.domain\") can never apply: it is shadowed by deny(\"java.util\") in the root block at byterails.dsl:2, and deny always wins",
                "      allow(\"java.util.concurrent\")",
            ),
            // The facade names a rules file by its full path.
            error.message!!.replace(Regex("""\S*byterails\.dsl"""), "byterails.dsl").lines(),
        )
    }

    @Test
    fun `Kotlin code in a declarative file is an error that names the script variant`() {
        val file = file("byterails.dsl", "val shared = \"org.slf4j\"\nbyterails { allow(shared) }\n")
        val error = assertFailsWith<ConfigException> { RulesLoader.load(file) }
        assertEquals(ConfigPhase.COMPILE, error.phase)
        assertTrue(error.message!!.contains("byterails.dsl:1:1: 'val' is Kotlin code"), error.message)
        assertTrue(error.message!!.contains("name the file byterails.kts"), error.message)
        // The same text is a script.
        assertEquals(listOf("org.slf4j"), RulesLoader.load(file("byterails.kts", file.readText())).rootRules.map { it.prefix.name })
    }

    @Test
    fun `a declarative file that does not exist is a settings error`() {
        val error = assertFailsWith<ConfigException> { RulesLoader.load(File(dir, "absent.dsl")) }
        assertEquals(ConfigPhase.SETTINGS, error.phase)
        assertTrue(error.message!!.endsWith("absent.dsl does not exist"), error.message)
    }
}
