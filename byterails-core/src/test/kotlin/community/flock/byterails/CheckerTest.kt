package community.flock.byterails

import community.flock.byterails.analysis.AnalyzedClass
import community.flock.byterails.analysis.ClassDirScanner
import community.flock.byterails.analysis.Site
import community.flock.byterails.check.CheckResult
import community.flock.byterails.check.Checker
import community.flock.byterails.check.SourceForm
import community.flock.byterails.check.Violation
import community.flock.byterails.check.ViolationKind
import community.flock.byterails.dsl.byterails
import community.flock.byterails.model.ClassName
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CheckerTest {

    private val result: CheckResult = Checker(Fixtures.rules()).check(ClassDirScanner.scan(Fixtures.classDirs))

    private fun of(kind: ViolationKind) = result.violations.filter { it.kind == kind }

    private fun on(className: String) = result.violations.filter { it.className.name == className }

    private fun Violation.targets(name: String) = target?.name == name

    @Test
    fun `an undeclared package is reported once per class`() {
        val undeclared = of(ViolationKind.UNDECLARED_PACKAGE)
        assertEquals(listOf("fixtures.undeclared.Stray"), undeclared.map { it.className.name })
        assertEquals("fixtures.undeclared.Stray lies in package fixtures.undeclared, which is not declared", undeclared[0].message)
    }

    @Test
    fun `a deny wins wherever the reference hides`() {
        val denied = on("fixtures.app.domain.OrderService").filter { it.kind == ViolationKind.DENIED }
        assertTrue(denied.any { it.targets("fixtures.lib.persistence.EntityManager") && it.occurrences.any { o -> (o.site as? Site.Method)?.name == "managers" } })
        assertTrue(denied.any { it.targets("fixtures.lib.persistence.PersistenceException") })
        assertEquals("deny(\"fixtures.lib.persistence\")", denied[0].rule?.text)
        assertEquals("fixtures.app.domain", denied[0].rule?.declaringPackage)
    }

    @Test
    fun `an exclusive owned elsewhere is reported with its owner`() {
        val exclusive = on("fixtures.app.domain.OrderService").filter { it.kind == ViolationKind.EXCLUSIVE }
        val lambda = exclusive.first { it.targets("fixtures.lib.web.RestTemplate") }
        assertTrue(lambda.lines.isNotEmpty(), "the lambda body has line numbers")
        assertEquals("exclusive(\"fixtures.lib.web\")", lambda.rule?.text)
        assertEquals("fixtures.app.infra.web", lambda.rule?.declaringPackage)
        assertTrue(exclusive.any { it.targets("fixtures.lib.jooq.DSLContext") }, "the local variable type is exclusive to persistence")
    }

    @Test
    fun `suspend lambda classes are checked as their own classes and fold into the violation of their source file`() {
        val lambda = Checker(Fixtures.rules()).checkClass(Fixtures.analyze("fixtures.app.domain.OrderService\$later\$fetch\$1"))
            .single { it.targets("fixtures.lib.web.RestTemplate") }
        assertEquals(ViolationKind.EXCLUSIVE, lambda.kind)
        assertEquals("fixtures.app.domain.OrderService", lambda.reportedClass.name, "a suspend lambda is reported under the class it was written in")
        val folded = on("fixtures.app.domain.OrderService").single { it.targets("fixtures.lib.web.RestTemplate") }
        assertTrue(folded.occurrences.any { it.className == lambda.className }, folded.occurrences.toString())
        assertTrue(result.violations.none { it.className == lambda.className }, "the lambda shares the imports of its file")
    }

    @Test
    fun `not allowed lists what the package may use`() {
        val notAllowed = on("fixtures.app.domain.OrderService").filter { it.kind == ViolationKind.NOT_ALLOWED }
        val timer = notAllowed.single { it.targets("fixtures.lib.util.Timer") }
        assertEquals(listOf("java.lang", "java.util", "kotlin", "org.jetbrains.annotations"), timer.allows)
        assertEquals("fixtures.app.domain.OrderService uses fixtures.lib.util.Timer, which no rule allows", timer.message)
    }

    @Test
    fun `compiler-emitted references carry a hint`() {
        val result = Checker(community.flock.byterails.dsl.byterails { pkg("fixtures.app.domain") })
            .check(sequenceOf(Fixtures.analyze("fixtures.app.domain.Order")))
        val hinted = result.violations.filter { it.hint != null }.map { it.target?.name to it.hint }
        assertTrue(hinted.any { (target, hint) -> target == "kotlin.Metadata" && hint!!.contains("allow(\"kotlin\")") }, hinted.toString())
        assertTrue(hinted.any { (target, hint) -> target == "java.lang.Object" && hint!!.contains("allow(\"java.lang\")") }, hinted.toString())
        assertTrue(hinted.any { (target, _) -> target == "org.jetbrains.annotations.NotNull" }, hinted.toString())
    }

    @Test
    fun `without base rules the standard library uses are replaced by one warning`() {
        val bare = Checker(community.flock.byterails.dsl.byterails { pkg("fixtures") }).check(ClassDirScanner.scan(Fixtures.classDirs))
        val (unlisted, listed) = bare.violations.partition { it.unlisted }
        assertTrue(unlisted.size >= 20, unlisted.size.toString())
        assertTrue(unlisted.all { it.kind == ViolationKind.NOT_ALLOWED && it.target!!.name.matches(Regex("(java|kotlin|org\\.jetbrains\\.annotations)\\..*")) })
        assertTrue(listed.none { it.target?.name?.startsWith("kotlin.") == true || it.target?.name?.startsWith("java.") == true })
        val warning = bare.warnings.single().message
        assertTrue(warning.startsWith("${unlisted.size} violations in "), warning)
        assertTrue(warning.contains("are not listed: they use the Kotlin and Java standard libraries, which no rule allows"), warning)
        assertTrue(warning.contains("baseRules \"kotlin\" in the build or kotlin() in the rules file"), warning)
        // The rules of the fixtures allow the languages, so what is left is few and deliberate: listed, no warning.
        assertTrue(result.warnings.none { it.message.contains("not listed") })
        assertTrue(result.violations.none { it.unlisted })
    }

    @Test
    fun `a constant leaves no trace and therefore no violation`() {
        assertTrue(result.violations.none { it.targets("fixtures.lib.config.Constants") })
        assertTrue(result.violations.none { it.targets("fixtures.lib.config.JavaConstants") })
    }

    @Test
    fun `java references are found in signatures, bootstrap arguments and record components`() {
        val javaUser = on("fixtures.app.javainterop.JavaUser")
        assertTrue(javaUser.any { it.kind == ViolationKind.NOT_ALLOWED && it.targets("fixtures.lib.persistence.EntityManager") && it.occurrences.any { o -> o.site == Site.Field("managers") } })
        assertTrue(javaUser.any { it.kind == ViolationKind.EXCLUSIVE && it.targets("fixtures.lib.web.RestTemplate") })
        val point = on("fixtures.app.javainterop.JavaUser\$Point")
        assertTrue(point.any { it.kind == ViolationKind.EXCLUSIVE && it.targets("fixtures.lib.jooq.DSLContext") })
        assertTrue(result.violations.none { it.targets("java.lang.invoke.StringConcatFactory") }, "java.lang covers java.lang.invoke")
    }

    @Test
    fun `naming applies to top-level classes the user wrote`() {
        val naming = of(ViolationKind.NAMING).map { it.className.name }
        assertEquals(
            listOf(
                "fixtures.app.application.HelpersKt",
                "fixtures.app.application.Wrong",
                "fixtures.app.infra.web.Whatever",
            ),
            naming,
        )
        val wrong = of(ViolationKind.NAMING).first { it.className.simpleName == "Wrong" }
        assertEquals("naming { endsWith(\"UseCase\") }", wrong.rule?.text)
        assertEquals("fixtures.app.application.Wrong must end with \"UseCase\"", wrong.message)
    }

    @Test
    fun `naming tests a Kotlin file class without its Kt suffix`() {
        val rules = byterails { pkg("com.acme.ports") { naming { endsWith("Port") } } }
        fun cls(simple: String, kotlinKind: Int?) =
            AnalyzedClass(ClassName.fromDotted("com.acme.ports.$simple"), "$simple.kt", 0, emptyList(), emptyList(), kotlinKind = kotlinKind)
        val checker = Checker(rules)
        assertEquals(emptyList(), checker.checkClass(cls("OrderPortKt", AnalyzedClass.KOTLIN_FILE_FACADE)), "OrderPort.kt is tested as OrderPort")
        assertEquals(emptyList(), checker.checkClass(cls("OrderPort", 1)))
        assertEquals(listOf(ViolationKind.NAMING), checker.checkClass(cls("OrderPortKt", 1)).map { it.kind }, "a class the developer named OrderPortKt keeps its name")
        assertEquals(listOf(ViolationKind.NAMING), checker.checkClass(cls("OrderPortKt", null)).map { it.kind }, "so does a Java class")
        assertEquals(listOf(ViolationKind.NAMING), checker.checkClass(cls("HelpersKt", AnalyzedClass.KOTLIN_FILE_FACADE)).map { it.kind }, "Helpers does not end with Port")
        val helpers = ClassDirScanner.scan(Fixtures.classDirs).single { it.name.name == "fixtures.app.application.HelpersKt" }
        assertEquals("Helpers", helpers.namingName, "the compiler marks the file class in its metadata")
    }

    @Test
    fun `the owner of an exclusive and packages that allow a library are clean`() {
        assertEquals(emptyList(), on("fixtures.app.infra.persistence.OrderRepository"))
        assertEquals(emptyList(), on("fixtures.app.infra.web.OrderController"))
        assertEquals(emptyList(), on("fixtures.app.application.PlaceOrderUseCase"))
        assertEquals(emptyList(), on("fixtures.app.application.PlaceOrderUseCase\$Companion"))
        assertEquals(emptyList(), on("fixtures.app.Application"))
        assertEquals(emptyList(), on("fixtures.lib.util.InlineKt"))
    }

    @Test
    fun `the result counts classes and packages and orders violations by package, source file and line`() {
        assertTrue(result.classCount > 20, "classCount=${result.classCount}")
        assertTrue(result.packageCount >= 11, "packageCount=${result.packageCount}")
        val places = result.violations.map { Triple(it.className.packageName, it.sourceFile ?: "", it.source?.line ?: Int.MAX_VALUE) }
        assertEquals(places.sortedWith(compareBy({ it.first }, { it.second }, { it.third })), places)
    }

    @Test
    fun `without the sources every violation is placed at a line the class file records`() {
        assertTrue(result.violations.all { it.sourceFile != null && it.source?.line != null }, result.violations.filter { it.source?.line == null }.toString())
        val references = result.violations.filter { it.target != null }
        assertTrue(references.all { it.source?.form == SourceForm.CLASS_FILE }, "nothing says whether an import names the type")
        val caught = on("fixtures.app.domain.OrderService").single { it.targets("java.io.PrintStream") }
        assertEquals(22, caught.source?.line, "the first line that uses the type")
        val signatureOnly = on("fixtures.app.domain.OrderService").single { it.targets("fixtures.lib.persistence.EntityManager") }
        assertEquals(11, signatureOnly.source?.line, "a type found in a signature only is placed at the first line of the class")
        val timed = on("fixtures.app.domain.OrderService").single { it.targets("fixtures.lib.util.Timer") }
        assertEquals(listOf(44), timed.lines, "code inlined from another file counts at the line of the call")
    }

    @Test
    fun `the same violation is reported once per source file and type, with every site as an occurrence`() {
        val keys = result.violations.map { Triple(it.sourceFile, it.target, it.kind) }
        assertEquals(keys.distinct().size, keys.size)
        val caught = on("fixtures.app.domain.OrderService").single { it.targets("java.io.PrintStream") }
        assertEquals(listOf("local", "caught"), caught.occurrences.map { it.member }.distinct())
        assertEquals(listOf(22, 28, 30), caught.lines)
    }

    @Test
    fun `members the compiler generated fold into the member the developer wrote`() {
        val point = on("fixtures.app.javainterop.JavaUser\$Point").single { it.targets("fixtures.lib.jooq.DSLContext") }
        assertEquals(listOf("ctx"), point.occurrences.mapNotNull { it.member }.distinct(), "the record component; accessor, constructor, equals, hashCode and toString are generated")
        assertEquals(5, point.occurrences.filter { it.member == null }.map { it.site }.distinct().size, point.occurrences.toString())
        val template = on("fixtures.app.domain.OrderService").single { it.targets("fixtures.lib.web.RestTemplate") }
        val (lambda, outer) = template.occurrences.partition { it.className.name == "fixtures.app.domain.OrderService\$later\$fetch\$1" }
        assertEquals(setOf("later"), lambda.map { it.member }.toSet(), "a suspend lambda is named after the method it was written in")
        assertEquals(setOf("lambdaOnly", "later"), outer.mapNotNull { it.member }.toSet(), "the lambda body method is named after its method")
        val customer = result.violations.single { it.className.name == "fixtures.slices.customers.domain.Customer" }
        assertEquals(listOf("bus", "the constructor", "rename"), customer.occurrences.mapNotNull { it.member }.distinct())
    }
}
