package community.flock.byterails

import community.flock.byterails.analysis.AnalyzedClass
import community.flock.byterails.analysis.Reference
import community.flock.byterails.analysis.Site
import community.flock.byterails.check.Checker
import community.flock.byterails.check.ViolationKind
import community.flock.byterails.dsl.byterails
import community.flock.byterails.model.ClassName
import community.flock.byterails.model.ConfigException
import community.flock.byterails.model.DeclarationRole
import community.flock.byterails.model.ModuleRules
import community.flock.byterails.model.ResolvedRuleSet
import community.flock.byterails.model.RuleKind
import community.flock.byterails.model.SlicePattern
import community.flock.byterails.model.withBasePackage
import community.flock.byterails.model.withModules
import community.flock.byterails.model.withSlices
import community.flock.byterails.report.ConsoleReporter
import community.flock.byterails.validation.RuleSetValidator
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The `slice { }` block of [SlicesTest], placed as `{pkg}.{slice}`: `com.acme.domain.orders` instead of `com.acme.orders.domain`. */
class SlicePatternTest {

    private val rulesFile = byterails {
        allow("kotlin")
        pkg("common")
        slice {
            exported("api")
            allow("org.slf4j")
            pkg("api")
            pkg("domain")
            pkg("application") { allow("domain"); allow("api") }
            pkg("infra") { allow("domain"); exclusive("org.jooq") }
        }
    }

    private val expanded = rulesFile.withSlices(listOf("orders", "customers"), SlicePattern.PKG_SLICE).withBasePackage("com.acme")

    private val resolved = ResolvedRuleSet(expanded)

    private fun declaration(name: String) = resolved.declarations.single { it.name == name && it.hasPackage }

    private fun cls(name: String, vararg uses: String) = AnalyzedClass(
        ClassName.fromDotted(name), "${name.substringAfterLast('.')}.kt", 0, emptyList(),
        uses.map { Reference(ClassName.fromDotted(it), Site.ClassHeader, null) },
    )

    @Test
    fun `every slice lies in a package under each layer, and its root has no package`() {
        assertEquals(
            listOf(
                "com.acme.common",
                "com.acme.orders", "com.acme.api.orders", "com.acme.domain.orders", "com.acme.application.orders", "com.acme.infra.orders",
                "com.acme.customers", "com.acme.api.customers", "com.acme.domain.customers", "com.acme.application.customers", "com.acme.infra.customers",
            ),
            expanded.packages.map { it.name },
        )
        val roots = expanded.packages.filter { it.role == DeclarationRole.SLICE_ROOT }
        assertEquals(listOf("com.acme.orders", "com.acme.customers"), roots.map { it.name })
        assertTrue(roots.none { it.hasPackage })
        assertNull(resolved.declarationFor("com.acme.orders"), "the slice has no package of its own")
        assertNull(resolved.declarationFor("com.acme.orders.domain"), "nor is the {slice}.{pkg} place of a layer declared")
        assertNull(resolved.declarationFor("com.acme.domain"), "a layer itself is not declared by the template")
        assertEquals("com.acme.domain.orders", resolved.declarationFor("com.acme.domain.orders.model")?.name, "a package of the slice covers its sub-packages")
    }

    @Test
    fun `template rules point at the slice's own package of each layer`() {
        assertEquals(listOf("com.acme.domain.orders", "com.acme.api.orders"), declaration("com.acme.application.orders").rules.map { it.prefix.name })
        val root = expanded.packages.first { it.name == "com.acme.orders" }
        assertEquals(listOf("org.slf4j", "com.acme.api.customers"), root.rules.map { it.prefix.name }, "org.slf4j as written, the other slice's api exported")
        assertTrue(root.rules[1].isExported)
    }

    @Test
    fun `the rules of the slice root reach every package of its slice and nothing else`() {
        assertEquals(
            listOf("kotlin", "org.slf4j", "com.acme.api.customers", "com.acme.domain.orders", "com.acme.api.orders"),
            resolved.effectiveRules(declaration("com.acme.application.orders")).map { it.rule.prefix.name },
            "the root block, then the slice root, then the package itself",
        )
        assertEquals(listOf("kotlin"), resolved.effectiveRules(declaration("com.acme.common")).map { it.rule.prefix.name })
        assertEquals(emptyList(), RuleSetValidator.validate(expanded), "no clash between the slices' copies and no cycle through exported")
    }

    @Test
    fun `an exclusive of the template is owned by that package of every slice`() {
        val jooq = resolved.exclusiveGroups.single()
        assertEquals(listOf("com.acme.infra.orders", "com.acme.infra.customers"), jooq.owners.map { it.name })
    }

    @Test
    fun `slices see each other only through exported packages`() {
        val checker = Checker(expanded)
        assertEquals(
            emptyList(),
            checker.checkClass(cls("com.acme.application.customers.RegisterCustomer", "com.acme.api.orders.OrderApi", "com.acme.domain.customers.Customer", "org.slf4j.Logger")),
        )
        val reach = checker.checkClass(cls("com.acme.application.customers.RegisterCustomer", "com.acme.domain.orders.Order")).single()
        assertEquals(ViolationKind.NOT_ALLOWED, reach.kind)
        assertEquals("com.acme.customers", reach.slice, "a violation names the slice it lies in")
        assertTrue("com.acme.api.orders" in reach.allows, reach.allows.toString())
        val exclusive = checker.checkClass(cls("com.acme.domain.customers.Customer", "org.jooq.DSLContext")).single()
        assertEquals(
            "com.acme.domain.customers.Customer uses org.jooq.DSLContext, which only com.acme.infra.orders and 1 more slice may use",
            exclusive.message,
        )
        val sameLayer = checker.checkClass(cls("com.acme.domain.customers.Customer", "com.acme.domain.orders.Order")).single()
        assertEquals(ViolationKind.NOT_ALLOWED, sameLayer.kind, "a layer does not join its slices")
    }

    @Test
    fun `a class where only the default pattern would put it is undeclared`() {
        val result = Checker(expanded).check(sequenceOf(cls("com.acme.orders.domain.Order"), cls("com.acme.orders.Facade")))
        assertEquals(listOf(ViolationKind.UNDECLARED_PACKAGE), result.violations.map { it.kind }.distinct())
        assertTrue(result.violations.all { it.declaration == null }, "the slice root is never the nearest declared package")
        val lines = ConsoleReporter.render(result)
        assertTrue(lines.any { it.trim().startsWith("com.acme.orders.domain") }, lines.joinToString("\n"))
    }

    @Test
    fun `a declaration of a layer holds the layer's own classes and passes its rules to that layer of every slice`() {
        val rules = byterails {
            allow("kotlin")
            pkg("domain") { allow("java.time") }
            slice {
                pkg("domain")
                pkg("infra") { allow("domain") }
            }
        }.withSlices(listOf("orders", "customers"), SlicePattern.PKG_SLICE).withBasePackage("com.acme")
        val layered = ResolvedRuleSet(rules)
        assertEquals("com.acme.domain", layered.declarationFor("com.acme.domain")?.name)
        val orders = layered.declarationFor("com.acme.domain.orders")!!
        assertEquals(listOf("com.acme.domain", "com.acme.orders", "com.acme.domain.orders"), layered.chain(orders).map { it.name })
        assertEquals(listOf("kotlin", "java.time"), layered.effectiveRules(orders).map { it.rule.prefix.name })
        val checker = Checker(rules)
        val across = checker.checkClass(cls("com.acme.domain.orders.Order", "com.acme.domain.customers.Customer")).single()
        assertEquals(ViolationKind.NOT_ALLOWED, across.kind, "the layer's subtree is its own, not that of the slices in it")
        assertEquals(emptyList(), RuleSetValidator.validate(rules))
    }

    /** A template with packages inside packages, as hexagonalSpring has. */
    private val nested = byterails {
        slice {
            naming { endsWith("Thing") }
            pkg("domain")
            pkg("application") {
                allow("adapters")
                allow("domain.model")
            }
            pkg("adapters") { allow("domain") }
            pkg("adapters.inbound") {
                deny("adapters.outbound")
                exclusive("org.springframework.web")
            }
            pkg("adapters.inbound.controllers") { naming { endsWith("Controller") } }
            pkg("adapters.outbound") { flat() }
            pkg("adapters.outbound.database") { exclusive("org.jooq") }
        }
    }.withSlices(listOf("orders", "customers"), SlicePattern.PKG_SLICE).withBasePackage("com.acme")

    @Test
    fun `a package of the template inherits from the packages of the template that enclose it`() {
        val nestedResolved = ResolvedRuleSet(nested)
        val controllers = nestedResolved.declarations.single { it.name == "com.acme.adapters.inbound.controllers.orders" }
        assertEquals(
            listOf("com.acme.orders", "com.acme.adapters.orders", "com.acme.adapters.inbound.orders", "com.acme.adapters.inbound.controllers.orders"),
            nestedResolved.chain(controllers).map { it.name },
            "the slice root and the enclosing packages of the template, of this slice only",
        )
        val effective = nestedResolved.effectiveRules(controllers).map { it.rule }
        assertTrue(effective.any { it.kind == RuleKind.ALLOW && it.prefix.name == "com.acme.domain.orders" })
        assertTrue(effective.any { it.kind == RuleKind.DENY && it.prefix.name == "com.acme.adapters.outbound.database.orders" })
        val database = nestedResolved.declarations.single { it.name == "com.acme.adapters.outbound.database.orders" }
        assertEquals(listOf("com.acme.orders", "com.acme.adapters.orders", "com.acme.adapters.outbound.database.orders"), nestedResolved.chain(database).map { it.name }, "a flat package passes nothing down")
        assertEquals("endsWith(\"Controller\")", nestedResolved.namingFor(controllers)?.second?.patterns?.single()?.text)
        assertEquals("endsWith(\"Thing\")", nestedResolved.namingFor(database)?.second?.patterns?.single()?.text, "the slice root's naming, as with {slice}.{pkg}")
        assertEquals(emptyList(), RuleSetValidator.validate(nested))
    }

    @Test
    fun `a prefix of the template stands for every package of the slice beneath it`() {
        val application = nested.packages.single { it.name == "com.acme.application.orders" }
        assertEquals(
            listOf(
                "com.acme.adapters.orders", "com.acme.adapters.inbound.orders", "com.acme.adapters.inbound.controllers.orders",
                "com.acme.adapters.outbound.orders", "com.acme.adapters.outbound.database.orders",
                "com.acme.domain.orders.model",
            ),
            application.rules.map { it.prefix.name },
            "adapters is every package under it in the slice; domain.model is a package inside domain's package of the slice",
        )
        val inbound = nested.packages.single { it.name == "com.acme.adapters.inbound.orders" }
        assertEquals(
            listOf("com.acme.adapters.outbound.orders", "com.acme.adapters.outbound.database.orders"),
            inbound.rules.filter { it.kind == RuleKind.DENY }.map { it.prefix.name },
        )
    }

    @Test
    fun `an exclusive reaches the packages of the template beneath its owner, as it does with the default pattern`() {
        val checker = Checker(nested)
        val web = "org.springframework.web.bind.annotation.GetMapping"
        assertEquals(emptyList(), checker.checkClass(cls("com.acme.adapters.inbound.controllers.orders.OrderController", web)))
        assertEquals(emptyList(), checker.checkClass(cls("com.acme.adapters.inbound.orders.OrderThing", web)))
        val outside = checker.checkClass(cls("com.acme.application.orders.PlaceThing", web)).single()
        assertEquals(ViolationKind.EXCLUSIVE, outside.kind)
        val misnamed = checker.checkClass(cls("com.acme.adapters.inbound.controllers.customers.CustomerThing")).single()
        assertEquals(ViolationKind.NAMING, misnamed.kind)
    }

    @Test
    fun `the same slice in two modules is two slices`() {
        val template = byterails {
            slice {
                allow("org.slf4j")
                pkg("domain")
            }
        }
        val rules = byterails { allow("kotlin") }.withModules(
            listOf(
                ModuleRules("orders", template, listOf("eu"), SlicePattern.PKG_SLICE),
                ModuleRules("billing", byterails { slice { pkg("domain") } }, listOf("eu"), SlicePattern.PKG_SLICE),
            ),
            "orders",
        ).withBasePackage("com.acme")
        val moduleResolved = ResolvedRuleSet(rules)
        val orders = moduleResolved.declarationFor("com.acme.orders.domain.eu")!!
        val billing = moduleResolved.declarationFor("com.acme.billing.domain.eu")!!
        assertEquals(listOf("com.acme.orders", "com.acme.orders.eu", "com.acme.orders.domain.eu"), moduleResolved.chain(orders).map { it.name })
        assertEquals(listOf("com.acme.billing", "com.acme.billing.eu", "com.acme.billing.domain.eu"), moduleResolved.chain(billing).map { it.name })
        assertFalse(moduleResolved.effectiveRules(billing).any { it.rule.prefix.name == "org.slf4j" })
        assertEquals(emptyList(), RuleSetValidator.validate(rules))
    }

    @Test
    fun `a template the pattern cannot place is an error`() {
        val noPackages = assertFailsWith<ConfigException> {
            byterails { slice { allow("org.slf4j") } }.withSlices(listOf("orders"), SlicePattern.PKG_SLICE)
        }
        assertTrue(noPackages.message!!.contains("declares no package"), noPackages.message)
        val stray = assertFailsWith<ConfigException> {
            byterails { slice { exported("api"); pkg("domain") } }.withSlices(listOf("orders"), SlicePattern.PKG_SLICE)
        }
        assertTrue(stray.message!!.contains("exported(\"api\") names no package of the slice { } block"), stray.message)
        // With {slice}.{pkg}, the slice root holds both.
        byterails { slice { exported("api"); pkg("domain") } }.withSlices(listOf("orders"))
    }

    @Test
    fun `the slice pattern puts the slice before or after the package`() {
        assertEquals(SlicePattern.SLICE_PKG, SlicePattern.parse(null))
        assertEquals(SlicePattern.SLICE_PKG, SlicePattern.parse(" "))
        assertEquals(SlicePattern.SLICE_PKG, SlicePattern.parse("{slice}.{pkg}"))
        assertEquals(SlicePattern.PKG_SLICE, SlicePattern.parse("{pkg}.{slice}"))
        assertEquals(SlicePattern.PKG_SLICE, SlicePattern.parse(" { pkg }.{ slice } "))
        val layer = assertFailsWith<ConfigException> { SlicePattern.parse("{layer}.{slice}") }
        assertEquals(
            "byterails: 1 problem in the build settings\n  the slice pattern \"{layer}.{slice}\" is not known; it is \"{slice}.{pkg}\" or \"{pkg}.{slice}\"; did you mean \"{pkg}.{slice}\"?",
            layer.message,
        )
        val dollar = assertFailsWith<ConfigException> { SlicePattern.parse("\${slice}.\${pkg}") }
        assertTrue(dollar.message!!.endsWith("did you mean \"{slice}.{pkg}\"?"), dollar.message)
        val word = assertFailsWith<ConfigException> { SlicePattern.parse("layerFirst") }
        assertTrue(word.message!!.endsWith("it is \"{slice}.{pkg}\" or \"{pkg}.{slice}\""), word.message)
    }

    @Test
    fun `the default pattern is unchanged`() {
        val default = rulesFile.withSlices(listOf("orders"), SlicePattern.SLICE_PKG).withBasePackage("com.acme")
        assertEquals(
            listOf("com.acme.common", "com.acme.orders", "com.acme.orders.api", "com.acme.orders.domain", "com.acme.orders.application", "com.acme.orders.infra"),
            default.packages.map { it.name },
        )
        assertTrue(default.packages.all { it.hasPackage })
    }
}
