package community.flock.byterails

import community.flock.byterails.analysis.Site
import community.flock.byterails.check.CheckResult
import community.flock.byterails.check.DeclarationRef
import community.flock.byterails.check.Occurrence
import community.flock.byterails.check.PackageRules
import community.flock.byterails.check.RuleRef
import community.flock.byterails.check.SourceForm
import community.flock.byterails.check.SourceRef
import community.flock.byterails.check.Violation
import community.flock.byterails.check.ViolationGroup
import community.flock.byterails.check.ViolationKind
import community.flock.byterails.model.ClassName
import community.flock.byterails.model.ConfigProblem
import community.flock.byterails.model.Severity
import community.flock.byterails.model.SourceLocation
import community.flock.byterails.report.ConsoleReporter
import community.flock.byterails.report.JsonReporter
import community.flock.byterails.report.VerboseReporter
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ReportersTest {

    private val domain = DeclarationRef("com.acme.domain", "pkg(\"com.acme.domain\")", SourceLocation("byterails.kts", 12), flat = false, isolated = false, ruleSet = null)

    private val order = ClassName.fromDotted("com.acme.domain.Order")
    private val orderService = ClassName.fromDotted("com.acme.domain.OrderService")
    private val shipping = ClassName.fromDotted("com.acme.domain.Shipping")
    private val shippingLambda = ClassName.fromDotted("com.acme.domain.Shipping\$send\$1")
    private val entityManager = ClassName.fromDotted("jakarta.persistence.EntityManager")
    private val restTemplate = ClassName.fromDotted("org.springframework.web.client.RestTemplate")
    private val restClient = ClassName.fromDotted("org.springframework.web.client.RestClient")
    private val restOperations = ClassName.fromDotted("org.springframework.web.client.RestOperations")
    private val invokeSuspend = Site.Method("invokeSuspend", "(Ljava/lang/Object;)Ljava/lang/Object;")

    private fun import(line: Int, name: String) = SourceRef(line, SourceForm.IMPORT, "import $name")

    private val denied = Violation(
        ViolationKind.DENIED,
        order,
        entityManager,
        RuleRef("deny(\"jakarta.persistence\")", "com.acme.domain", SourceLocation("byterails.kts", 14), "pkg(\"com.acme.domain\")"),
        listOf(Occurrence(Site.Field("entityManager"), null, "entityManager", order, entityManager)),
        emptyList(),
        domain,
        null,
        "Order.kt",
        "com.acme.domain.Order uses jakarta.persistence.EntityManager, which deny(\"jakarta.persistence\") forbids",
        "com.acme.domain uses jakarta.persistence, which deny(\"jakarta.persistence\") forbids",
        "lift the deny",
        clause = "uses jakarta.persistence, which deny(\"jakarta.persistence\") forbids",
        source = import(5, "jakarta.persistence.EntityManager"),
    )

    private val notAllowed = Violation(
        ViolationKind.NOT_ALLOWED,
        orderService,
        restTemplate,
        null,
        listOf(
            Occurrence(Site.Method("place", "(Lcom/acme/domain/Order;)V"), 42, "place", orderService, restTemplate),
            Occurrence(Site.Method("place", "(Lcom/acme/domain/Order;)V"), 44, "place", orderService, restTemplate),
            Occurrence(Site.Method("getClient", "()Lorg/springframework/web/client/RestTemplate;"), null, null, orderService, restTemplate),
            Occurrence(Site.Field("client"), null, "client", orderService, restTemplate),
        ),
        listOf("com.acme.domain", "java.lang", "java.time", "java.util", "kotlin"),
        domain,
        null,
        "OrderService.kt",
        "com.acme.domain.OrderService uses org.springframework.web.client.RestTemplate, which no rule allows",
        "com.acme.domain uses org.springframework.web.client, which no rule allows",
        "add allow(\"org.springframework.web.client\") to pkg(\"com.acme.domain\")",
        clause = "uses org.springframework.web.client, which no rule allows",
        source = import(7, "org.springframework.web.client.RestTemplate"),
    )

    /** One import that Shipping and a suspend lambda written in Shipping.send both use: one violation. */
    private val notAllowedAgain = notAllowed.copy(
        className = shipping,
        occurrences = listOf(
            Occurrence(Site.Field("client"), null, "client", shipping, restClient),
            Occurrence(invokeSuspend, 61, "send", shippingLambda, restClient),
        ),
        target = restClient,
        sourceFile = "Shipping.kt",
        message = "com.acme.domain.Shipping uses org.springframework.web.client.RestClient, which no rule allows",
        source = import(4, "org.springframework.web.client.RestClient"),
    )

    /** The suspend lambda writes a type out in full: reported under Shipping, at that line. */
    private val qualified = notAllowedAgain.copy(
        className = shippingLambda,
        owner = shipping,
        target = restOperations,
        occurrences = listOf(Occurrence(invokeSuspend, 61, "send", shippingLambda, restOperations)),
        message = "com.acme.domain.Shipping\$send\$1 uses org.springframework.web.client.RestOperations, which no rule allows",
        source = SourceRef(61, SourceForm.QUALIFIED, "org.springframework.web.client.RestOperations"),
    )

    private val result = CheckResult(listOf(denied, notAllowed, notAllowedAgain, qualified), 1204, 17, emptyList())

    @Test
    fun `console output follows the documented shape`() {
        assertEquals(
            listOf(
                "byterails: package com.acme.domain: 4 violations",
                "  declared pkg(\"com.acme.domain\") at byterails.kts:12",
                "  may use  com.acme.domain, java.lang, java.time, java.util, kotlin",
                "  NOT ALLOWED  uses org.springframework.web.client, which no rule allows",
                "    fix      add allow(\"org.springframework.web.client\") to pkg(\"com.acme.domain\")",
                "    OrderService.kt:7  import org.springframework.web.client.RestTemplate",
                "    Shipping.kt:4      import org.springframework.web.client.RestClient",
                "    Shipping.kt:61     org.springframework.web.client.RestOperations written out in full",
                "  DENIED       uses jakarta.persistence, which deny(\"jakarta.persistence\") forbids",
                "    rule     deny(\"jakarta.persistence\") in pkg(\"com.acme.domain\") at byterails.kts:14",
                "    fix      lift the deny",
                "    Order.kt:5  import jakarta.persistence.EntityManager",
                "",
                "byterails: 4 violations in 2 groups, 1,204 classes, 17 packages",
            ),
            ConsoleReporter.render(result),
        )
    }

    @Test
    fun `a type the source does not name is placed at its first use, and so is every type of a source that was not read`() {
        val inferred = notAllowed.copy(source = SourceRef(42, SourceForm.USE, restTemplate.name))
        val unread = notAllowedAgain.copy(source = SourceRef(61, SourceForm.CLASS_FILE, restClient.name))
        val unplaced = qualified.copy(sourceFile = null, source = SourceRef(null, SourceForm.CLASS_FILE, restOperations.name))
        assertEquals(
            listOf(
                "  (no source file)    Shipping uses org.springframework.web.client.RestOperations",
                "  OrderService.kt:42  OrderService uses org.springframework.web.client.RestTemplate without an import",
                "  Shipping.kt:61      Shipping uses org.springframework.web.client.RestClient",
            ),
            ConsoleReporter.render(ViolationGroup.of(listOf(inferred, unread, unplaced)).single()).takeLast(3),
        )
    }

    @Test
    fun `a clean result is one line`() {
        val lines = ConsoleReporter.render(CheckResult(emptyList(), 3, 1, emptyList()))
        assertEquals(listOf("byterails: 0 violations in 3 classes, 1 package"), lines)
    }

    @Test
    fun `a group is cut after ten members and names the switch that prints the rest`() {
        val many = (1..23).map { i ->
            notAllowed.copy(
                className = ClassName.fromDotted("com.acme.domain.Service$i"),
                sourceFile = "Service$i.kt",
                source = import(i, "org.springframework.web.client.RestTemplate"),
            )
        }
        val lines = ConsoleReporter.render(CheckResult(many, 30, 1, emptyList()), "-Pbyterails.verbose=true")
        assertEquals("byterails: package com.acme.domain: 23 violations", lines[0])
        assertEquals("  NOT ALLOWED  uses org.springframework.web.client, which no rule allows", lines[3])
        assertEquals("    Service1.kt:1    import org.springframework.web.client.RestTemplate", lines[5])
        assertEquals("    Service18.kt:18  import org.springframework.web.client.RestTemplate", lines[14], "rows are ordered by source file")
        assertEquals("    ... and 13 more; -Pbyterails.verbose=true prints them all", lines[15])
        assertEquals("", lines[16])
        assertEquals("byterails: 23 violations in 1 group, 30 classes, 1 package", lines[17])
        assertEquals(18, lines.size)
    }

    @Test
    fun `a different deciding rule or target package is another group`() {
        val otherRule = denied.copy(
            className = ClassName.fromDotted("com.acme.domain.Line"),
            target = ClassName.fromDotted("jakarta.persistence.Entity"),
            rule = RuleRef("deny(\"jakarta\")", null, SourceLocation("byterails.kts", 3)),
            headline = "com.acme.domain uses jakarta.persistence, which deny(\"jakarta\") forbids",
        )
        val otherTarget = denied.copy(
            target = ClassName.fromDotted("jakarta.validation.Valid"),
            headline = "com.acme.domain uses jakarta.validation, which deny(\"jakarta.persistence\") forbids",
            source = import(6, "jakarta.validation.Valid"),
        )
        val groups = ViolationGroup.of(listOf(denied, otherRule, otherTarget))
        assertEquals(
            listOf("jakarta.persistence" to "deny(\"jakarta\")", "jakarta.persistence" to "deny(\"jakarta.persistence\")", "jakarta.validation" to "deny(\"jakarta.persistence\")"),
            groups.map { it.targetPackage to it.rule?.text },
        )
        assertEquals("  rule     deny(\"jakarta\") at the top of byterails.kts:3", ConsoleReporter.render(groups[0])[1])
    }

    private val stray = Violation(
        ViolationKind.UNDECLARED_PACKAGE, ClassName.fromDotted("com.acme.stray.One"), null, null, emptyList(), emptyList(),
        DeclarationRef("com.acme", "pkg(\"com.acme\")", SourceLocation("byterails.kts", 5), flat = true, isolated = false, ruleSet = null), null, "One.kt",
        "com.acme.stray.One lies in package com.acme.stray, which is not declared; pkg(\"com.acme\") at byterails.kts:5 is flat and covers no sub-packages",
        "package com.acme.stray is not declared; pkg(\"com.acme\") at byterails.kts:5 is flat and covers no sub-packages",
        "declare it with pkg(\"com.acme.stray\") in the rules file, or move its classes into a declared package",
        source = SourceRef(1, SourceForm.PACKAGE, "com.acme.stray"),
    )

    private val misnamed = Violation(
        ViolationKind.NAMING, order, null,
        RuleRef("naming { endsWith(\"UseCase\") }", "com.acme.domain", SourceLocation("byterails.kts", 9), "pkg(\"com.acme.domain\")"), emptyList(), emptyList(), null, null, "Order.kt",
        "com.acme.domain.Order must end with \"UseCase\"",
        "classes in com.acme.domain must end with \"UseCase\"",
        "rename the classes, or move them out of com.acme.domain",
        clause = "classes must end with \"UseCase\"",
        source = SourceRef(9, SourceForm.CLASS, "com.acme.domain.Order"),
    )

    @Test
    fun `the per-class kinds list their classes, and one undeclared package is one block`() {
        val violations = listOf(stray, stray.copy(className = ClassName.fromDotted("com.acme.stray.Two"), sourceFile = "Two.kt"), misnamed)
        val lines = ConsoleReporter.render(CheckResult(violations, 3, 2, emptyList()))
        assertEquals(
            listOf(
                "byterails: UNDECLARED   package com.acme.stray is not declared; pkg(\"com.acme\") at byterails.kts:5 is flat and covers no sub-packages",
                "  fix      declare it with pkg(\"com.acme.stray\") in the rules file, or move its classes into a declared package",
                "  com.acme.stray  2 classes  One.kt:1, Two.kt:1",
                "",
                "byterails: package com.acme.domain: 1 violation",
                "  NAMING       classes must end with \"UseCase\"",
                "    rule     naming { endsWith(\"UseCase\") } in pkg(\"com.acme.domain\") at byterails.kts:9",
                "    fix      rename the classes, or move them out of com.acme.domain",
                "    Order.kt:9  Order",
                "",
                "byterails: 3 violations in 2 groups, 3 classes, 2 packages",
            ),
            lines,
        )
    }

    @Test
    fun `several undeclared packages are one table, capped at twenty`() {
        val packages = (1..23).map { i ->
            val name = "com.acme.p${i.toString().padStart(2, '0')}"
            stray.copy(
                className = ClassName.fromDotted("$name.Thing"), sourceFile = "Thing.kt", declaration = if (i == 1) stray.declaration else null,
                headline = "package $name is not declared", fix = "declare it with pkg(\"$name\") in the rules file, or move its classes into a declared package",
            )
        }
        val lines = ConsoleReporter.render(CheckResult(packages, 23, 23, emptyList()))
        assertEquals("byterails: UNDECLARED   23 packages are not declared", lines[0])
        assertEquals("  fix      declare each with pkg(\"...\") in the rules file, or move its classes into a declared package; only declared packages may exist", lines[1])
        assertEquals("  com.acme.p01  1 class  Thing.kt:1   under flat pkg(\"com.acme\") at byterails.kts:5, which covers no sub-packages", lines[2])
        assertEquals("  com.acme.p20  1 class  Thing.kt:1", lines[21])
        assertEquals("  ... and 3 more packages; --verbose lists every package and class", lines[22])
        assertEquals("byterails: 23 violations in 1 group, 23 classes, 23 packages", lines.last())
    }

    @Test
    fun `rule sets get a legend once, warnings come last and are counted`() {
        val fromSet = notAllowed.copy(
            allows = listOf("[hexagonal]"),
            ruleSets = mapOf("hexagonal" to "the language baseline: kotlin, java.lang"),
            declaration = DeclarationRef("com.acme.domain", "pkg(\"com.acme.domain\")", null, flat = false, isolated = true, ruleSet = "hexagonal"),
            fix = "add pkg(\"domain\") { allow(\"org.springframework.web.client\") } to the rules file",
        )
        val warning = ConfigProblem(Severity.WARNING, "packages depend on each other in a cycle: a -> b -> a", SourceLocation("byterails.kts", 7))
        val other = fromSet.copy(target = restClient, source = import(8, "org.springframework.web.client.RestClient"))
        val lines = ConsoleReporter.render(CheckResult(listOf(fromSet, other), 2, 1, listOf(warning)))
        assertEquals(
            listOf(
                "byterails: package com.acme.domain: 2 violations",
                "  declared pkg(\"com.acme.domain\") from the hexagonal rule set, isolated",
                "  may use  [hexagonal]",
                "  NOT ALLOWED  uses org.springframework.web.client, which no rule allows",
                "    fix      add pkg(\"domain\") { allow(\"org.springframework.web.client\") } to the rules file",
                "    OrderService.kt:7  import org.springframework.web.client.RestTemplate",
                "    OrderService.kt:8  import org.springframework.web.client.RestClient",
                "",
                "byterails: [hexagonal] stands for the language baseline: kotlin, java.lang",
                "byterails: warning: byterails.kts:7: packages depend on each other in a cycle: a -> b -> a",
                "byterails: 2 violations in 1 group, 2 classes, 1 package, 1 warning",
            ),
            lines,
        )
    }

    @Test
    fun `violations are grouped per slice and under it per package`() {
        fun inSlice(violation: Violation, slice: String, pkg: String) = violation.copy(
            className = ClassName.fromDotted("com.acme.$slice.$pkg.${violation.className.simpleName}"),
            slice = "com.acme.$slice",
            declaration = null,
        )
        val violations = listOf(
            inSlice(denied, "orders", "domain"), inSlice(notAllowed, "orders", "domain"), inSlice(notAllowed, "orders", "infra"),
            inSlice(denied, "customers", "domain"), denied,
        )
        val lines = ConsoleReporter.render(CheckResult(violations, 5, 4, emptyList()))
        assertEquals(
            listOf(
                "byterails: outside the slices: 1 violation in 1 package",
                "byterails: package com.acme.domain: 1 violation",
                "byterails: slice com.acme.customers: 1 violation in 1 package",
                "byterails: package com.acme.customers.domain: 1 violation",
                "byterails: slice com.acme.orders: 3 violations in 2 packages",
                "byterails: package com.acme.orders.domain: 2 violations",
                "byterails: package com.acme.orders.infra: 1 violation",
                "byterails: 5 violations in 5 groups, 5 classes, 4 packages",
            ),
            lines.filter { it.startsWith("byterails:") },
        )
        val orders = lines.indexOf("byterails: package com.acme.orders.domain: 2 violations")
        assertEquals("  may use  com.acme.domain, java.lang, java.time, java.util, kotlin", lines[orders + 1])
        assertEquals("  NOT ALLOWED  uses org.springframework.web.client, which no rule allows", lines[orders + 2])
    }

    @Test
    fun `unlisted violations are counted and not printed`() {
        val noise = (1..30).map { i ->
            notAllowed.copy(className = ClassName.fromDotted("com.acme.domain.Service$i"), target = ClassName.fromDotted("kotlin.Metadata"), unlisted = true)
        }
        val warning = ConfigProblem(Severity.WARNING, "30 violations in 30 classes are not listed", null)
        val lines = ConsoleReporter.render(CheckResult(noise + denied, 1204, 17, listOf(warning)))
        assertEquals(
            listOf(
                "byterails: package com.acme.domain: 1 violation",
                "  declared pkg(\"com.acme.domain\") at byterails.kts:12",
                "  DENIED       uses jakarta.persistence, which deny(\"jakarta.persistence\") forbids",
                "    rule     deny(\"jakarta.persistence\") in pkg(\"com.acme.domain\") at byterails.kts:14",
                "    fix      lift the deny",
                "    Order.kt:5  import jakarta.persistence.EntityManager",
                "",
                "byterails: warning: 30 violations in 30 classes are not listed",
                "byterails: 31 violations (30 not listed) in 1 group, 1,204 classes, 17 packages, 1 warning",
            ),
            lines,
        )
        assertTrue(JsonReporter.render(CheckResult(noise, 30, 1, emptyList())).contains("\"unlisted\": true"))
    }

    @Test
    fun `a long list of allows wraps at commas`() {
        val wide = notAllowed.copy(allows = (1..12).map { "org.springframework.module$it.sub$it" })
        val lines = ConsoleReporter.render(ViolationGroup.of(listOf(wide)).single())
        assertTrue(lines[2].startsWith("  may use  org.springframework.module1.sub1, ") && lines[2].endsWith(","), lines[2])
        assertTrue(lines[3].startsWith("           org.springframework.module"), lines[3])
        assertTrue(lines.all { it.length <= 112 }, lines.joinToString("\n"))
    }

    @Test
    fun `verbose output has one line per reference and the rules of every package`() {
        val rules = mapOf(
            "com.acme.domain" to PackageRules(
                domain,
                listOf(
                    RuleRef("allow(\"kotlin\")", null, SourceLocation("byterails.kts", 2)),
                    RuleRef("deny(\"jakarta.persistence\")", "com.acme.domain", SourceLocation("byterails.kts", 14), "pkg(\"com.acme.domain\")"),
                ),
            ),
        )
        val may = "no rule allows it; pkg(\"com.acme.domain\") at byterails.kts:12 may use com.acme.domain, java.lang, java.time, java.util, kotlin"
        val lambdaBody = "com.acme.domain.Shipping\$send\$1.invokeSuspend(Ljava/lang/Object;)Ljava/lang/Object;"
        assertEquals(
            listOf(
                "byterails: DENIED       Order.kt:5  import jakarta.persistence.EntityManager; deny(\"jakarta.persistence\") in pkg(\"com.acme.domain\") at byterails.kts:14",
                "byterails:              Order.kt  com.acme.domain.Order.entityManager uses jakarta.persistence.EntityManager",
                "byterails: NOT ALLOWED  OrderService.kt:7  import org.springframework.web.client.RestTemplate; $may",
                "byterails:              OrderService.kt:42  com.acme.domain.OrderService.place(Lcom/acme/domain/Order;)V uses org.springframework.web.client.RestTemplate",
                "byterails:              OrderService.kt:44  com.acme.domain.OrderService.place(Lcom/acme/domain/Order;)V uses org.springframework.web.client.RestTemplate",
                "byterails:              OrderService.kt  com.acme.domain.OrderService.getClient()Lorg/springframework/web/client/RestTemplate; uses org.springframework.web.client.RestTemplate (generated)",
                "byterails:              OrderService.kt  com.acme.domain.OrderService.client uses org.springframework.web.client.RestTemplate",
                "byterails: NOT ALLOWED  Shipping.kt:4  import org.springframework.web.client.RestClient; $may",
                "byterails:              Shipping.kt  com.acme.domain.Shipping.client uses org.springframework.web.client.RestClient",
                "byterails:              Shipping.kt:61  $lambdaBody uses org.springframework.web.client.RestClient",
                "byterails: NOT ALLOWED  Shipping.kt:61  org.springframework.web.client.RestOperations written out in full; $may",
                "byterails:              Shipping.kt:61  $lambdaBody uses org.springframework.web.client.RestOperations",
                "byterails: rules of com.acme.domain: pkg(\"com.acme.domain\") at byterails.kts:12",
                "byterails:   allow(\"kotlin\") at the top of byterails.kts:2",
                "byterails:   deny(\"jakarta.persistence\") in pkg(\"com.acme.domain\") at byterails.kts:14",
            ),
            VerboseReporter.render(result.copy(packageRules = rules)),
        )
        assertEquals(
            listOf("byterails: NAMING       Order.kt:9  com.acme.domain.Order must end with \"UseCase\"; naming { endsWith(\"UseCase\") } in pkg(\"com.acme.domain\") at byterails.kts:9"),
            VerboseReporter.render(misnamed),
        )
    }

    @Test
    fun `json carries the same facts, one violation per import with its file and line and every site`() {
        val json = JsonReporter.render(result)
        assertTrue(json.contains("\"schema\": 3"))
        assertTrue(json.contains("\"classes\": 1204"))
        assertTrue(json.contains("\"kind\": \"DENIED\""))
        assertTrue(json.contains("\"sourceFile\": \"Order.kt\", \"line\": 5, \"source\": {\"form\": \"import\", \"text\": \"import jakarta.persistence.EntityManager\"}"), json)
        assertTrue(json.contains("\"line\": 61, \"source\": {\"form\": \"qualified\", \"text\": \"org.springframework.web.client.RestOperations\"}"), json)
        val site = "{\"class\": \"com.acme.domain.Order\", \"target\": \"jakarta.persistence.EntityManager\", \"kind\": \"field\", \"name\": \"entityManager\", \"member\": \"entityManager\"}"
        assertTrue(json.contains("\"sites\": [$site]"), json)
        assertTrue(json.contains("\"kind\": \"method\", \"name\": \"place\", \"descriptor\": \"(Lcom/acme/domain/Order;)V\", \"line\": 42, \"member\": \"place\"}"))
        assertTrue(json.contains("\"kind\": \"method\", \"name\": \"getClient\", \"descriptor\": \"()Lorg/springframework/web/client/RestTemplate;\", \"generated\": true}"))
        assertTrue(json.contains("{\"class\": \"com.acme.domain.Shipping\$send\$1\", \"target\": \"org.springframework.web.client.RestClient\", \"kind\": \"method\""), "a site names its class: $json")
        assertTrue(!json.contains("\"targets\""), "an import of one type lists no targets")
        val wildcard = notAllowed.copy(
            occurrences = notAllowed.occurrences + Occurrence(Site.Field("other"), null, "other", orderService, restClient),
            source = import(3, "org.springframework.web.client.*"),
        )
        val both = "\"targets\": [\"org.springframework.web.client.RestTemplate\", \"org.springframework.web.client.RestClient\"]"
        assertTrue(JsonReporter.render(CheckResult(listOf(wildcard), 1, 1, emptyList())).contains(both), "a wildcard lists the types it brings in")
        assertTrue(json.contains("\"rule\": {\"text\": \"deny(\\\"jakarta.persistence\\\")\", \"package\": \"com.acme.domain\", \"block\": \"pkg(\\\"com.acme.domain\\\")\", \"location\": \"byterails.kts:14\"}"))
        assertTrue(json.contains("\"allows\": [\"com.acme.domain\", \"java.lang\", \"java.time\", \"java.util\", \"kotlin\"]"))
        assertTrue(json.contains("\"declaration\": {\"package\": \"com.acme.domain\", \"text\": \"pkg(\\\"com.acme.domain\\\")\", \"location\": \"byterails.kts:12\", \"flat\": false, \"isolated\": false}"))
        assertTrue(json.contains("\"owner\": \"com.acme.domain.Shipping\""))
        assertTrue(json.contains("\"fix\": \"lift the deny\""))
        assertTrue(json.trim().endsWith("}"))
    }
}
