package community.flock.byterails

import community.flock.byterails.analysis.AnalyzedClass
import community.flock.byterails.analysis.Reference
import community.flock.byterails.analysis.Site
import community.flock.byterails.check.CheckResult
import community.flock.byterails.check.Checker
import community.flock.byterails.dsl.byterails
import community.flock.byterails.model.ClassName
import community.flock.byterails.model.ModuleRules
import community.flock.byterails.model.RuleSet
import community.flock.byterails.model.withBasePackage
import community.flock.byterails.model.withModules
import community.flock.byterails.model.withSlices
import community.flock.byterails.report.ConsoleReporter
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** An allow that no class uses is a warning: byterails is a whitelist, and the allow can be removed. */
class UnusedAllowsTest {

    private val dir: File = Files.createTempDirectory("byterails-unused").toFile()

    private fun cls(name: String, vararg uses: String) = AnalyzedClass(
        ClassName.fromDotted(name), "${name.substringAfterLast('.')}.kt", 0, emptyList(),
        (uses.toList() + "java.lang.Object").map { Reference(ClassName.fromDotted(it), Site.ClassHeader, 1) },
    )

    /** The rules of a `byterails.dsl` with [text], so every rule has the line it is on. */
    private fun load(text: String, basePackage: String? = null, slices: List<String>? = null): Pair<RuleSet, String> {
        val file = File(dir, "byterails.dsl").apply { writeText(text.trimIndent() + "\n") }
        return Byterails.load(file, basePackage = basePackage, slices = slices).ruleSet to file.absoluteFile.normalize().path
    }

    private fun check(rules: RuleSet, allClasses: Boolean, vararg classes: AnalyzedClass): CheckResult =
        Checker(rules, allClasses = allClasses).check(classes.asSequence())

    private fun CheckResult.unused(): List<String> = warnings.map { it.toString() }.filter { "is never used" in it }

    @Test
    fun `an allow no class uses is a warning at its line, named as the file writes it`() {
        val (rules, file) = load(
            """
            byterails {
                allow("java.lang")
                allow("java.time")
                pkg("domain") {
                    allow("api")
                    allow("org.slf4j")
                }
                pkg("api") {
                    allow("domain")
                }
            }
            """,
            basePackage = "com.acme",
        )
        val result = check(rules, true, cls("com.acme.domain.Order", "com.acme.api.Port"), cls("com.acme.api.Port"))
        assertEquals(
            listOf(
                "$file:3: allow(\"java.time\") in the root block is never used: no class it applies to references java.time, so it has no effect and can be removed",
                "$file:6: allow(\"org.slf4j\") in pkg(\"domain\") is never used: no class it applies to references org.slf4j, so it has no effect and can be removed",
                "$file:9: allow(\"domain\") in pkg(\"api\") is never used: no class it applies to references com.acme.domain, so it has no effect and can be removed",
            ),
            result.unused(),
        )
        assertTrue(result.isClean, result.violations.toString())
        val console = ConsoleReporter.render(result, "--verbose")
        assertTrue(console.any { it.startsWith("byterails: warning: $file:3: allow(\"java.time\")") }, console.joinToString("\n"))
        assertTrue(console.last().endsWith("3 warnings"), console.last())
    }

    @Test
    fun `an allow another allow overlaps is used when what both allow is used`() {
        val (rules, _) = load(
            """
            byterails {
                allow("java")
                allow("java.lang")
                pkg("com.acme")
            }
            """,
        )
        assertEquals(emptyList(), check(rules, true, cls("com.acme.Order")).unused())
    }

    @Test
    fun `a run that does not see every class judges no allow outside the module being checked`() {
        val (rules, _) = load(
            """
            byterails {
                allow("java.lang")
                allow("java.time")
                pkg("com.acme") { allow("org.slf4j") }
            }
            """,
        )
        assertEquals(emptyList(), check(rules, false, cls("com.acme.Order")).warnings)
    }

    @Test
    fun `a line of the slice template is used when one slice uses it, and reported once when none does`() {
        val (rules, file) = load(
            """
            byterails {
                allow("java.lang")
                slice {
                    exported("api")
                    allow("org.slf4j")
                    pkg("api")
                    pkg("domain")
                    pkg("application") {
                        allow("domain")
                        allow("infra")
                    }
                    pkg("infra")
                }
            }
            """,
            basePackage = "com.acme",
            slices = listOf("orders", "customers"),
        )
        val result = check(
            rules, true,
            cls("com.acme.orders.application.PlaceOrder", "com.acme.orders.domain.Order"),
            cls("com.acme.customers.application.Register"),
            cls("com.acme.orders.domain.Order"),
        )
        assertEquals(
            listOf(
                "$file:5: allow(\"org.slf4j\") in slice { } is never used: no class it applies to references org.slf4j, so it has no effect and can be removed",
                "$file:10: allow(\"infra\") in pkg(\"application\") of slice { } is never used: no class it applies to references infra of its slice, so it has no effect and can be removed",
            ),
            result.unused(),
        )
    }

    @Test
    fun `the same holds for rules written in code, which have no line`() {
        val rules = byterails {
            allow("java.lang")
            slice {
                pkg("domain")
                pkg("application") {
                    allow("domain")
                    allow("infra")
                }
                pkg("infra")
            }
        }.withSlices(listOf("orders", "customers"))
        val result = check(rules, true, cls("orders.application.PlaceOrder", "orders.domain.Order"), cls("customers.application.Register"))
        assertEquals(
            listOf("allow(\"infra\") in pkg(\"application\") of slice { } is never used: no class it applies to references infra of its slice, so it has no effect and can be removed"),
            result.unused(),
        )
    }

    @Test
    fun `an allowAnything that nothing needs is reported`() {
        val rules = byterails { pkg("com.acme.app") { allowAnything() } }
        assertEquals(
            listOf("allowAnything() in pkg(\"com.acme.app\") is never used: no class it applies to references anything outside its own package, so it has no effect and can be removed"),
            check(rules, true, inPackage).unused(),
        )
        assertEquals(emptyList(), check(rules, true, inPackage, cls("com.acme.app.Wiring", "org.slf4j.Logger")).unused())
    }

    /** A class that references its own package alone, so that nothing it uses needs an allow. */
    private val inPackage = AnalyzedClass(
        ClassName.fromDotted("com.acme.app.Main"), "Main.kt", 0, emptyList(),
        listOf(Reference(ClassName.fromDotted("com.acme.app.Wiring"), Site.ClassHeader, 1)),
    )

    @Test
    fun `a build with modules judges the allows of the module being checked, and leaves the shared root file alone`() {
        val root = byterails {
            allow("java.lang")
            allow("java.time")
            pkg("common")
        }
        val orders = ModuleRules(
            "orders",
            byterails {
                exported("api")
                allow("org.slf4j")
                pkg("api")
                pkg("domain") { allow("api") }
            },
        )
        val customers = ModuleRules("customers", byterails { allow("org.jooq"); pkg("domain") })
        val rules = root.withModules(listOf(orders, customers), "orders").withBasePackage("com.acme")
        val classes = arrayOf(cls("com.acme.orders.domain.Order", "com.acme.orders.api.Port"), cls("com.acme.orders.api.Port"))
        assertEquals(
            listOf("allow(\"org.slf4j\") at the top of the rules file of module \"orders\" is never used: no class it applies to references org.slf4j, so it has no effect and can be removed"),
            check(rules, false, *classes).unused(),
        )
        val everything = check(rules, true, *classes).unused()
        assertTrue(everything.any { it.startsWith("allow(\"java.time\") in the root block") }, everything.toString())
    }

    @Test
    fun `a run without classes reports nothing`() {
        val rules = byterails { allow("java.time"); pkg("com.acme") }
        assertEquals(emptyList(), check(rules, true).warnings)
    }
}
