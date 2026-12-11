package community.flock.byterails

import community.flock.byterails.analysis.AnalyzedClass
import community.flock.byterails.analysis.Reference
import community.flock.byterails.analysis.Site
import community.flock.byterails.check.Checker
import community.flock.byterails.dsl.byterails
import community.flock.byterails.model.ClassName
import community.flock.byterails.model.ConfigException
import community.flock.byterails.model.withBasePackage
import community.flock.byterails.model.withSlices
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame

class BasePackageTest {

    private val relative = byterails {
        allow("kotlin")
        allow("domain")
        pkg("domain")
        pkg("application") {
            allow("domain.model")
            exclusive("org.jooq")
        }
        pkg("infra.web") { allow("application") }
    }

    @Test
    fun `declarations are prefixed and rules that point into the tree follow`() {
        val resolved = relative.withBasePackage("com.acme")
        assertEquals(listOf("com.acme.domain", "com.acme.application", "com.acme.infra.web"), resolved.packages.map { it.name })
        assertEquals(listOf("kotlin", "com.acme.domain"), resolved.rootRules.map { it.prefix.name })
        val application = resolved.packages[1]
        assertEquals(listOf("com.acme.domain.model", "org.jooq"), application.rules.map { it.prefix.name })
        assertEquals(listOf("com.acme.application"), resolved.packages[2].rules.map { it.prefix.name })
    }

    @Test
    fun `a class directly in a flat package is named relative to the base package too`() {
        val resolved = byterails {
            pkg("application") { flat() }
            pkg("application.Application") {
                allow("application.ApplicationConfiguration")
                allow("application.config")
            }
        }.withBasePackage("com.acme")
        assertEquals(listOf("com.acme.application.ApplicationConfiguration", "application.config"), resolved.packages[1].rules.map { it.prefix.name })
    }

    @Test
    fun `rule locations survive`() {
        val resolved = relative.withBasePackage("com.acme")
        assertEquals(relative.packages[1].rules[0].location, resolved.packages[1].rules[0].location)
    }

    @Test
    fun `no base package leaves the rule set alone`() {
        assertSame(relative, relative.withBasePackage(null))
        assertSame(relative, relative.withBasePackage(" "))
    }

    @Test
    fun `a malformed base package is a configuration error`() {
        val error = assertFailsWith<ConfigException> { relative.withBasePackage("com.acme.") }
        assertEquals(true, error.message!!.contains("base package"), error.message)
    }

    @Test
    fun `the resolved rule set checks classes under the base`() {
        val rules = byterails {
            allow("kotlin")
            allow("java.lang")
            allow("java.util")
            allow("org.jetbrains.annotations")
            pkg("lib")
            pkg("app")
            pkg("app.domain") { deny("lib.persistence") }
            pkg("app.application") { allow("app.domain"); naming { endsWith("UseCase") } }
            pkg("app.infra.persistence") { allow("app.domain"); allow("lib.persistence"); exclusive("lib.jooq") }
            pkg("app.infra.web") { allow("app.application"); exclusive("lib.web"); naming { endsWith("Controller"); endsWith("Advice") } }
            pkg("app.javainterop")
            slice {
                exported("api")
                pkg("api")
                pkg("domain")
                pkg("application") { allow("domain"); allow("api") }
                pkg("infra") { allow("domain"); exclusive("lib.messaging") }
            }
        }.withSlices(listOf("slices.orders", "slices.customers")).withBasePackage("fixtures")
        val result = Byterails.check(rules, Fixtures.classDirs)
        val expected = Byterails.check(Fixtures.rules(), Fixtures.classDirs)
        assertEquals(expected.violations.map { it.kind to it.className.name }, result.violations.map { it.kind to it.className.name })
    }

    private fun cls(name: String, vararg uses: String) = AnalyzedClass(
        ClassName.fromDotted(name), "${name.substringAfterLast('.')}.kt", 0, emptyList(),
        uses.map { Reference(ClassName.fromDotted(it), Site.ClassHeader, null) },
    )

    @Test
    fun `a fix names a package as the rules file writes it, relative to the base package`() {
        val checker = Checker(relative.withBasePackage("com.acme"))
        val domain = checker.checkClass(cls("com.acme.domain.Order", "com.acme.application.PlaceOrder", "org.jooq.DSLContext", "org.slf4j.Logger"))
        assertEquals(
            listOf(
                "add allow(\"application\") to pkg(\"domain\")",
                "move the code to com.acme.application, or add exclusive(\"org.jooq\") to pkg(\"domain\") to own it too",
                "add allow(\"org.slf4j\") to pkg(\"domain\")",
            ),
            domain.map { it.fix },
        )
        assertEquals("com.acme.domain uses com.acme.application, which no rule allows", domain[0].headline, "the sentence keeps the full name")
        val stray = checker.checkClass(cls("com.acme.stray.Thing")).single()
        assertEquals("declare it with pkg(\"stray\") in the rules file, or move its classes into a declared package", stray.fix)
        val root = checker.checkClass(cls("com.acme.Main")).single()
        assertEquals("declare it with basePackage { } in the rules file, or move its classes into a declared package", root.fix)
    }

    @Test
    fun `a fix keeps the full name without a base package and for a package outside the declared tree`() {
        val full = byterails {
            pkg("com.acme.domain")
            pkg("com.acme.application")
        }
        val plain = Checker(full).checkClass(cls("com.acme.domain.Order", "com.acme.application.PlaceOrder")).single()
        assertEquals("add allow(\"com.acme.application\") to pkg(\"com.acme.domain\")", plain.fix)
        // Under the base package but in no declared package: the rules file would not read the short form relative to the base.
        val based = Checker(relative.withBasePackage("com.acme")).checkClass(cls("com.acme.domain.Order", "com.acme.generated.Tables")).single()
        assertEquals("add allow(\"com.acme.generated\") to pkg(\"domain\")", based.fix)
    }
}
