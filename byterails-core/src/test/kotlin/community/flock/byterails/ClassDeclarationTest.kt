package community.flock.byterails

import community.flock.byterails.check.CheckResult
import community.flock.byterails.check.Checker
import community.flock.byterails.check.Violation
import community.flock.byterails.check.ViolationKind
import community.flock.byterails.dsl.PackageBuilder
import community.flock.byterails.dsl.byterails
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A declaration that names a class, such as `pkg("fixtures.app.Bootstrap")`, gives that class rules of its own. */
class ClassDeclarationTest {

    private val bootstrap = listOf("fixtures.app.Bootstrap", "fixtures.app.Bootstrap\$Inner", "fixtures.app.BootstrapKt")

    private fun rules(app: PackageBuilder.() -> Unit, declaration: String, block: PackageBuilder.() -> Unit) =
        byterails {
            allow("kotlin")
            allow("java.lang")
            allow("java.io")
            allow("org.jetbrains.annotations")
            pkg("fixtures.app", app)
            pkg(declaration, block)
        }

    private fun check(app: PackageBuilder.() -> Unit = {}, declaration: String = "fixtures.app.Bootstrap", block: PackageBuilder.() -> Unit): CheckResult =
        Checker(rules(app, declaration, block)).check((bootstrap + "fixtures.app.Application").asSequence().map(Fixtures::analyze))

    /** The violations of every class, before those of one source file fold into one per type. */
    private fun byClass(app: PackageBuilder.() -> Unit = {}, block: PackageBuilder.() -> Unit): Map<String, List<Violation>> {
        val checker = Checker(rules(app, "fixtures.app.Bootstrap", block))
        return (bootstrap + "fixtures.app.Application").associateWith { checker.checkClass(Fixtures.analyze(it)) }
    }

    private fun Map<String, List<Violation>>.with(kind: ViolationKind): Set<String> =
        filterValues { violations -> violations.any { it.kind == kind && it.target?.name == "fixtures.app.Application" } }.keys

    @Test
    fun `it covers the class, its nested classes and its Kotlin file class, and the rest of the package keeps the rules of the package`() {
        val byClass = byClass { deny("fixtures.app.Application") }
        for (className in bootstrap) {
            val denied = byClass.getValue(className).single()
            assertEquals(ViolationKind.DENIED, denied.kind, className)
            assertEquals("fixtures.app.Application", denied.target?.name)
            assertEquals("fixtures.app.Bootstrap", denied.declaration?.name, className)
        }
        assertEquals(emptyList(), byClass.getValue("fixtures.app.Application"))
        val result = check { deny("fixtures.app.Application") }
        assertEquals(bootstrap.toSet(), result.violations.single().occurrences.map { it.className.name }.toSet(), "one source file, one violation")
        assertEquals(setOf("fixtures.app.Bootstrap"), result.packageRules.keys, "the verbose output lists the rules of the class under its declaration")
    }

    @Test
    fun `inside a package it inherits the rules of the package, and isolated cuts them off`() {
        val inherits = check(app = { allow("fixtures.app.Application") }) { }
        assertTrue(inherits.violations.isEmpty(), inherits.violations.toString())
        assertEquals(bootstrap.toSet(), byClass(app = { allow("fixtures.app.Application") }) { isolated() }.with(ViolationKind.NOT_ALLOWED))
    }

    @Test
    fun `like any declaration it does not reach the rest of its package without an allow`() {
        val byClass = byClass { }
        assertEquals(bootstrap.toSet(), byClass.with(ViolationKind.NOT_ALLOWED))
        assertTrue(byClass.values.flatten().all { it.kind == ViolationKind.NOT_ALLOWED && it.target?.name == "fixtures.app.Application" })
        assertTrue(check { allow("fixtures.app.Application") }.violations.isEmpty())
    }

    @Test
    fun `in a flat package it inherits nothing from the package`() {
        assertEquals(bootstrap.toSet(), byClass(app = { flat(); allow("fixtures.app.Application") }) { }.with(ViolationKind.NOT_ALLOWED))
    }

    @Test
    fun `a declaration that names a class no class has is a warning`() {
        val result = check(declaration = "fixtures.app.Bootstrapp") { }
        val warning = result.warnings.single()
        assertEquals(
            "pkg(\"fixtures.app.Bootstrapp\") names the class fixtures.app.Bootstrapp, which is not among the checked classes; " +
                "a declaration of a class covers that class, its nested classes and the Kotlin file class BootstrappKt, " +
                "so correct the name, because the rules of this block do not reach any class",
            warning.message,
        )
        assertEquals(emptyList(), check { allow("fixtures.app.Application") }.warnings)
    }

    @Test
    fun `a misspelled class that is one edit away from a declared one is reported once`() {
        val rules = byterails {
            allow("kotlin")
            allow("java.lang")
            allow("java.io")
            allow("org.jetbrains.annotations")
            pkg("fixtures.app")
            pkg("fixtures.app.Bootstrap") { allow("fixtures.app.Application") }
            pkg("fixtures.app.Bootstrapp")
        }
        val warnings = Checker(rules).check((bootstrap + "fixtures.app.Application").asSequence().map(Fixtures::analyze)).warnings
        assertTrue(warnings.single().message.contains("is one edit away from pkg(\"fixtures.app.Bootstrap\")"), warnings.toString())
    }
}
