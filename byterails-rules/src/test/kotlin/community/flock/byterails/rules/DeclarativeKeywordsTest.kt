package community.flock.byterails.rules

import community.flock.byterails.declarative.DeclarativeRules
import community.flock.byterails.model.ConfigException
import community.flock.byterails.script.RulesLoader
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** The keywords of the shipped rule sets in a declarative `byterails.dsl`, against the same text as a script. */
class DeclarativeKeywordsTest {

    private val rules = """
        byterails {
            kotlin()
            java()
            hexagonalSpring()
            pkg("api") { allow("org.slf4j") }
            slice {
                hexagonal()
                pkg("config")
            }
        }
    """.trimIndent()

    @Test
    fun `the shipped rule sets apply by the keyword they have in a script`() {
        val dir = Files.createTempDirectory("byterails-keywords").toFile()
        val script = RulesLoader.load(File(dir, "byterails.kts").apply { writeText(rules) }, displayName = "rules")
        val declarative = RulesLoader.load(File(dir, "byterails.dsl").apply { writeText(rules) }, displayName = "rules")
        assertTrue(declarative.rootRules.any { it.group == Kotlin.group })
        assertTrue(declarative.sliceTemplate!!.packages.any { it.group == Hexagonal.group })
        assertEquals(script, declarative)
    }

    @Test
    fun `a set that declares more than slice packages has no keyword in a slice block, as in a script`() {
        val error = assertFailsWith<ConfigException> { DeclarativeRules.load("byterails {\n    slice { hexagonalSpring() }\n}", "byterails.dsl") }
        assertEquals(
            "byterails.dsl:2:13: 'hexagonalSpring' is not allowed in 'slice'. Allowed here: exported, allow, deny, exclusive, naming, pkg, hexagonal",
            error.problems.single().toString(),
        )
    }
}
