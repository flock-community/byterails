package community.flock.byterails.rules

import community.flock.byterails.dsl.byterails
import community.flock.byterails.model.Severity
import community.flock.byterails.check.ViolationKind
import community.flock.byterails.check.Checker
import community.flock.byterails.analysis.Site
import community.flock.byterails.analysis.Reference
import community.flock.byterails.analysis.AnalyzedClass
import community.flock.byterails.model.ClassName
import community.flock.byterails.model.Prefix
import community.flock.byterails.model.ResolvedRuleSet
import community.flock.byterails.model.RuleKind
import community.flock.byterails.model.RuleSet
import community.flock.byterails.model.SlicePattern
import community.flock.byterails.model.withBasePackage
import community.flock.byterails.model.withSlices
import community.flock.byterails.validation.RuleSetValidator
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class HexagonalSpringTest {

    /** The build alone: kotlin plus the layout, two slices, base package `com.acme`. */
    private val fromBuild = RuleSet(emptyList(), emptyList())
        .withBaseRules(listOf("kotlin"))
        .withDefaultRules(listOf("hexagonalSpring"), sliced = true)
        .withSlices(listOf("orders", "customers"))
        .withBasePackage("com.acme")

    private val resolved = ResolvedRuleSet(fromBuild)

    private fun declaration(name: String) = fromBuild.packages.first { it.name == name }

    private fun effective(name: String) = resolved.effectiveRules(declaration(name)).map { it.rule }

    @Test
    fun `the layout declares the base package, config and the slice packages`() {
        val perSlice = listOf(
            "", ".domain.model", ".domain.ports", ".domain.services", ".application",
            ".adapters.inbound", ".adapters.inbound.controllers", ".adapters.inbound.controllers.error",
            ".adapters.outbound", ".adapters.outbound.database", ".adapters.outbound.database.mappers", ".adapters.outbound.database.model",
        )
        assertEquals(
            listOf("com.acme", "com.acme.config") + perSlice.map { "com.acme.orders$it" } + perSlice.map { "com.acme.customers$it" },
            fromBuild.packages.map { it.name },
        )
    }

    @Test
    fun `the base package is flat, so slices are not covered by it and inherit nothing from it`() {
        val base = declaration("com.acme")
        assertTrue(base.flat)
        assertEquals(base, resolved.declarationFor("com.acme"))
        assertEquals("com.acme.orders", resolved.declarationFor("com.acme.orders")?.name)
        assertEquals(null, resolved.declarationFor("com.acme.shipping"), "an undeclared sibling stays undeclared")
        assertFalse(resolved.chain(declaration("com.acme.orders.application")).contains(base))
        assertEquals(null, resolved.namingFor(declaration("com.acme.orders"))?.second, "the Application naming stays at the base")
        assertEquals(listOf("endsWith(\"Application\")", "endsWith(\"ApplicationKt\")"), base.naming?.patterns?.map { it.text })
    }

    @Test
    fun `the application class and config may reference anything except what another package owns`() {
        val config = declaration("com.acme.config")
        assertTrue(effective("com.acme.config").any { it.kind == RuleKind.ALLOW && it.prefix.isRoot })
        assertTrue(effective("com.acme").any { it.kind == RuleKind.ALLOW && it.prefix.isRoot }, "the base package rewrite must not turn the root allow into allow(\"com.acme\")")
        assertTrue(config.rules.any { it.kind == RuleKind.EXCLUSIVE && it.prefix.name == HexagonalSpring.SPRING_CONFIGURATION })
        val configuration = ClassName.fromDotted(HexagonalSpring.SPRING_CONFIGURATION)
        val owner = resolved.exclusiveGroups.single { it.prefix.covers(configuration) }
        assertEquals(listOf(config), owner.owners)
        assertTrue(Prefix.ROOT.covers(ClassName.fromDotted("org.apache.kafka.clients.producer.KafkaProducer")))
    }

    @Test
    fun `the domain is isolated and flat and allows the standard libraries and stereotypes`() {
        val model = declaration("com.acme.orders.domain.model")
        assertTrue(model.isolated && model.flat)
        // The kotlin base rules reach the isolated domain too.
        val kotlin = listOf("kotlin", "org.jetbrains.annotations") + Java.STANDARD_LIBRARY
        assertEquals(kotlin + HexagonalSpring.DOMAIN_BASELINE, effective("com.acme.orders.domain.model").map { it.prefix.name })
        assertEquals(
            kotlin + HexagonalSpring.DOMAIN_BASELINE + "com.acme.orders.domain.model" + "com.acme.orders.domain.ports",
            effective("com.acme.orders.domain.services").map { it.prefix.name },
        )
        assertEquals(listOf("endsWith(\"Port\")", "endsWith(\"PortKt\")"), declaration("com.acme.orders.domain.ports").naming?.patterns?.map { it.text })
        // The slice root is deep because it carries the slice's rules, so a class directly in domain falls
        // back to it and gets the slice root's rules: no domain access, no layer of its own.
        val sliceRoot = declaration("com.acme.orders")
        assertEquals(sliceRoot, resolved.declarationFor("com.acme.orders.domain"))
        assertEquals(sliceRoot, resolved.declarationFor("com.acme.orders.domain.model.money"), "a flat package has no sub-packages")
        assertFalse(resolved.effectiveRules(sliceRoot).any { it.rule.prefix.name.startsWith("com.acme.orders.domain") })
    }

    @Test
    fun `adapters point inwards and the controllers own the Spring web annotations in every slice`() {
        val inbound = effective("com.acme.orders.adapters.inbound")
        assertTrue(inbound.any { it.kind == RuleKind.DENY && it.prefix.name == "com.acme.orders.domain.ports" })
        assertTrue(inbound.any { it.kind == RuleKind.DENY && it.prefix.name == "com.acme.orders.adapters.outbound" })
        assertTrue(inbound.any { it.kind == RuleKind.ALLOW && it.prefix.name == "com.acme.orders.application" })
        val controllers = effective("com.acme.orders.adapters.inbound.controllers")
        assertTrue(controllers.any { it.kind == RuleKind.ALLOW && it.prefix.name == "org.springframework.http" }, "an external prefix is never prefixed with the slice")
        val webBind = resolved.exclusiveGroups.single { it.prefix.name == HexagonalSpring.SPRING_WEB_BIND }
        assertEquals(listOf("com.acme.orders.adapters.inbound.controllers", "com.acme.customers.adapters.inbound.controllers"), webBind.owners.map { it.name })
        assertTrue(effective("com.acme.orders.adapters.inbound.controllers.error").any { it.prefix.name == "org.springframework.web" })
        val database = declaration("com.acme.orders.adapters.outbound.database")
        assertTrue(database.flat)
        assertTrue(database.rules.any { it.prefix.name == "com.acme.orders.adapters.outbound.database.model" })
        assertTrue(effective("com.acme.orders.adapters.outbound.database.model").any { it.prefix.name == "org.springframework.data" })
    }

    @Test
    fun `the layout validates cleanly with the standard library sets and a widening rules file`() {
        assertEquals(emptyList(), RuleSetValidator.validate(fromBuild))
        val widened = byterails {
            kotlin()
            deny("javax.swing")
            hexagonalSpring()
            slice {
                allow("org.slf4j")
                pkg("adapters.inbound.kafka") {
                    allow("org.springframework.kafka")
                    allow("org.springframework.stereotype")
                }
            }
        }.withSlices(listOf("orders")).withBasePackage("com.acme")
        assertEquals(emptyList(), RuleSetValidator.validate(widened))
        val kafka = ResolvedRuleSet(widened)
        val listener = kafka.declarationFor("com.acme.orders.adapters.inbound.kafka")!!
        val names = kafka.effectiveRules(listener).map { it.rule.prefix.name }
        assertTrue("org.springframework.kafka" in names && "org.slf4j" in names && "com.acme.orders.domain.services" in names, names.toString())
        assertFalse("org.slf4j" in kafka.effectiveRules(kafka.declarationFor("com.acme.orders.domain.model")!!).map { it.rule.prefix.name }, "the domain stays isolated")
    }

    @Test
    fun `from the rules file the layout goes under the base package without a slice block and into the template with one`() {
        val plain = byterails { hexagonalSpring() }.withBasePackage("com.acme")
        assertEquals(listOf("com.acme", "com.acme.config", "com.acme.domain.model"), plain.packages.map { it.name }.take(3))
        assertEquals(null, plain.sliceTemplate)
        val sliced = byterails {
            hexagonalSpring()
            slice { pkg("api") }
        }
        assertEquals(listOf("", "config"), sliced.packages.map { it.name })
        assertEquals(listOf("api", "domain.model"), sliced.sliceTemplate?.packages?.map { it.name }?.take(2))
    }

    /** The layout plus what a rules file adds for generated handler interfaces and a shared kernel. */
    private val extended = byterails {
        kotlin()
        hexagonalSpring()
        pkg("api") {
            allowAnything()
            exclusive(HexagonalSpring.SPRING_WEB_BIND)
        }
        pkg("reporting") { allowAnything() }
        slice {
            pkg("domain.ports") { allow("customers.domain.model") }
        }
    }.withSlices(listOf("orders", "customers")).withBasePackage("com.acme")

    private fun cls(name: String, vararg uses: String) = AnalyzedClass(
        ClassName.fromDotted(name), "${name.substringAfterLast('.')}.kt", 0, emptyList(),
        uses.map { Reference(ClassName.fromDotted(it), Site.ClassHeader, null) },
    )

    @Test
    fun `a package of the rules file owns the web annotations together with the controllers`() {
        assertEquals(emptyList(), RuleSetValidator.validate(extended).filter { it.severity == Severity.ERROR })
        val checker = Checker(extended)
        val getMapping = "org.springframework.web.bind.annotation.GetMapping"
        assertEquals(emptyList(), checker.checkClass(cls("com.acme.api.GetOrders", getMapping)))
        assertEquals(emptyList(), checker.checkClass(cls("com.acme.orders.adapters.inbound.controllers.OrderController", getMapping)))
        val other = checker.checkClass(cls("com.acme.reporting.Report", getMapping)).single()
        assertEquals(ViolationKind.EXCLUSIVE, other.kind)
        assertEquals(
            "com.acme.reporting uses org.springframework.web.bind.annotation, which only " +
                "com.acme.orders.adapters.inbound.controllers and 1 more slice, and com.acme.api may use",
            other.headline,
        )
        assertEquals("from the hexagonalSpring rule set, and in pkg(\"com.acme.api\")", other.rule?.where)
        assertEquals(
            "move the code to com.acme.orders.adapters.inbound.controllers, or add exclusive(\"org.springframework.web.bind.annotation\") to pkg(\"reporting\") to own it too",
            other.fix,
        )
    }

    @Test
    fun `the rules file opens the isolated domain to a shared kernel by declaring the package too`() {
        val ports = ResolvedRuleSet(extended).declarations.single { it.name == "com.acme.orders.domain.ports" }
        assertTrue(ports.isolated && ports.flat)
        val checker = Checker(extended)
        assertEquals(emptyList(), checker.checkClass(cls("com.acme.orders.domain.ports.OrderPort", "com.acme.customers.domain.model.Customer")))
        // The other domain packages of the set are as they were, and so is everything the file did not name.
        val model = checker.checkClass(cls("com.acme.orders.domain.model.Order", "com.acme.customers.domain.model.Customer")).single()
        assertEquals(ViolationKind.NOT_ALLOWED, model.kind)
        assertEquals("add pkg(\"domain.model\") { allow(\"customers.domain.model\") } to slice { }", model.fix)
        val logging = checker.checkClass(cls("com.acme.orders.domain.ports.OrderPort", "org.slf4j.Logger")).single()
        assertEquals("add allow(\"org.slf4j\") to pkg(\"domain.ports\") in slice { }", logging.fix)
        assertEquals(listOf("[hexagonalSpring]", "[kotlin]", "com.acme.customers.domain.model"), logging.allows)
    }

    @Test
    fun `a misspelled package of the layout is a warning, since it declares a new package`() {
        val rules = byterails {
            kotlin()
            hexagonalSpring()
            slice {
                pkg("domain.modle") { allow("customers.domain.model") }
            }
        }.withSlices(listOf("orders", "customers")).withBasePackage("com.acme")
        val result = Checker(rules).check(sequenceOf(cls("com.acme.orders.domain.model.Order")))
        // Built in code the line has no location, so each slice reports its own; a rules file reports the line once.
        assertEquals(2, result.warnings.size, result.warnings.toString())
        val warning = result.warnings.first()
        assertEquals(Severity.WARNING, warning.severity)
        assertTrue(
            warning.message.startsWith(
                "pkg(\"orders.domain.modle\") declares com.acme.orders.domain.modle, which has no classes and is one edit away from " +
                    "pkg(\"com.acme.orders.domain.model\") from the hexagonalSpring rule set, isolated",
            ),
            warning.message,
        )
    }

    /** The same layout with the slice pattern `{pkg}.{slice}`, the slices inside the layers: `com.acme.domain.model.orders`. */
    private val slicesInLayers = RuleSet(emptyList(), emptyList())
        .withBaseRules(listOf("kotlin"))
        .withDefaultRules(listOf("hexagonalSpring"), sliced = true)
        .withSlices(listOf("orders", "customers"), SlicePattern.PKG_SLICE)
        .withBasePackage("com.acme")

    @Test
    fun `slices in the layers, every slice lies in each package of the layout`() {
        val layers = listOf(
            "domain.model", "domain.ports", "domain.services", "application",
            "adapters.inbound", "adapters.inbound.controllers", "adapters.inbound.controllers.error",
            "adapters.outbound", "adapters.outbound.database", "adapters.outbound.database.mappers", "adapters.outbound.database.model",
        )
        assertEquals(
            listOf("com.acme", "com.acme.config") +
                listOf("com.acme.orders") + layers.map { "com.acme.$it.orders" } +
                listOf("com.acme.customers") + layers.map { "com.acme.$it.customers" },
            slicesInLayers.packages.map { it.name },
        )
        assertEquals(emptyList(), RuleSetValidator.validate(slicesInLayers))
    }

    @Test
    fun `slices in the layers, the layout allows and forbids what it does with the slices on top`() {
        val checker = Checker(slicesInLayers)
        val getMapping = "org.springframework.web.bind.annotation.GetMapping"
        assertEquals(
            emptyList(),
            checker.checkClass(
                cls(
                    "com.acme.adapters.inbound.controllers.orders.OrderController", getMapping, "org.springframework.http.ResponseEntity",
                    "com.acme.application.orders.PlaceOrder", "com.acme.domain.services.orders.OrderService", "com.acme.domain.model.orders.Order",
                ),
            ),
            "the controllers inherit what adapters.inbound may use",
        )
        val outbound = checker.checkClass(cls("com.acme.adapters.inbound.controllers.orders.OrderController", "com.acme.adapters.outbound.database.orders.OrderTable")).single()
        assertEquals(ViolationKind.DENIED, outbound.kind)
        assertEquals("deny(\"com.acme.adapters.outbound.database.orders\")", outbound.rule?.text, "deny(\"adapters.outbound\") stands for every package beneath it")
        val web = checker.checkClass(cls("com.acme.application.orders.PlaceOrder", getMapping)).single()
        assertEquals(ViolationKind.EXCLUSIVE, web.kind)
        assertTrue(web.message.endsWith("which only com.acme.adapters.inbound.controllers.orders and 1 more slice may use"), web.message)
        assertEquals(
            emptyList(),
            checker.checkClass(cls("com.acme.adapters.inbound.controllers.error.orders.ErrorAdvice", getMapping, "org.springframework.web.servlet.NoHandlerFoundException")),
            "the error handlers lie inside the controllers that own the web annotations",
        )
        val misnamed = checker.checkClass(cls("com.acme.domain.ports.orders.OrderGateway", "com.acme.domain.model.orders.Order")).single()
        assertEquals(ViolationKind.NAMING, misnamed.kind)
    }

    @Test
    fun `slices in the layers, a fix in the slice block names the slice's packages as the template does`() {
        val checker = Checker(slicesInLayers)
        val inward = checker.checkClass(cls("com.acme.domain.model.orders.Order", "com.acme.application.orders.PlaceOrder")).single()
        assertEquals(ViolationKind.NOT_ALLOWED, inward.kind)
        assertEquals("add pkg(\"domain.model\") { allow(\"application\") } to slice { }", inward.fix)
        val across = checker.checkClass(cls("com.acme.domain.model.orders.Order", "com.acme.domain.model.customers.Customer")).single()
        assertEquals(
            "add pkg(\"domain.model\") { allow(\"com.acme.domain.model.customers\") } to slice { }",
            across.fix,
            "another slice's package is written out in full, since inside slice { } domain.model.customers would be read relative to the slice",
        )
        val applied = byterails {
            kotlin()
            hexagonalSpring()
            slice {
                pkg("domain.model") { allow("com.acme.domain.model.customers") }
            }
        }.withSlices(listOf("orders", "customers"), SlicePattern.PKG_SLICE).withBasePackage("com.acme")
        assertEquals(emptyList(), Checker(applied).checkClass(cls("com.acme.domain.model.orders.Order", "com.acme.domain.model.customers.Customer")), "the fix, applied, settles it")
    }
}
