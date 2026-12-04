package community.flock.byterails

import community.flock.byterails.analysis.AnalyzedClass
import community.flock.byterails.analysis.InlinedLines
import community.flock.byterails.analysis.Reference
import community.flock.byterails.analysis.Site
import community.flock.byterails.analysis.SourceText
import community.flock.byterails.check.Checker
import community.flock.byterails.check.SourceForm
import community.flock.byterails.check.SourceRef
import community.flock.byterails.check.Violation
import community.flock.byterails.check.ViolationKind
import community.flock.byterails.dsl.byterails
import community.flock.byterails.model.ClassName
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SourceLocatorTest {

    @Test
    fun `imports are read with their line, whatever form they take`() {
        val kotlin = SourceText(
            """
            @file:JvmName("Orders")
            package com.acme.domain

            import org.acme.Money
            import org.acme.`in`.Thing as Other
            import org.acme.util.*
            import org.acme.util.format // a comment after an import
            """.trimIndent(),
            kotlin = true,
        )
        assertEquals(2, kotlin.packageLine)
        assertEquals(
            listOf("4 import org.acme.Money", "5 import org.acme.in.Thing as Other", "6 import org.acme.util.*", "7 import org.acme.util.format"),
            kotlin.imports.map { "${it.line} ${it.statement}" },
        )
        val java = SourceText("package com.acme;\nimport java.util.List; import static org.acme.Util.*;\nimport static org.acme.Util.format;\n", kotlin = false)
        assertEquals(
            listOf("2 import java.util.List", "2 import static org.acme.Util.*", "3 import static org.acme.Util.format"),
            java.imports.map { "${it.line} ${it.statement}" },
        )
        assertEquals(null, SourceText("class Default {}", kotlin = false).packageLine)
    }

    @Test
    fun `a name in a comment or a string is not code, and every line keeps its number`() {
        val text = SourceText(
            """
            package com.acme
            /* org.acme.Order in a comment
               /* nested */ org.acme.Order still in it */
            // import org.acme.Hidden
            val a = "org.acme.Order"
            val b = ""${'"'}
                org.acme.Order
            ""${'"'}
            val c: org.acme.Order? = null
            val d = 'x'; val e = org.acme.Order.create()
            val f = my.org.acme.Order
            val g: org.acme.OrderLine? = null
            """.trimIndent(),
            kotlin = true,
        )
        assertEquals(emptyList(), text.imports)
        assertEquals(listOf(9, 10), text.qualifiedLines("org.acme.Order"))
        val java = SourceText("/* a /* b */ org.acme.Order x;\nString s = \"\\\"org.acme.Order\";", kotlin = false)
        assertEquals(listOf(1), java.qualifiedLines("org.acme.Order"), "a Java block comment does not nest")
    }

    @Test
    fun `the declaration of a class is found by its name`() {
        val text = SourceText("package a\n\n@JvmInline\nvalue class OrderId(val v: String)\n\ndata class Order(val id: OrderId)\nenum class Kind { A }\n", kotlin = true)
        assertEquals(6, text.declarationLine("Order"))
        assertEquals(4, text.declarationLine("OrderId"))
        assertEquals(7, text.declarationLine("Kind"))
        assertEquals(null, text.declarationLine("OrderKt"))
    }

    @Test
    fun `code inlined from another file is mapped to the line of its call`() {
        val smap = """
            SMAP
            OrderService.kt
            Kotlin
            *S Kotlin
            *F
            + 1 OrderService.kt
            fixtures/app/domain/OrderService
            + 2 Inline.kt
            fixtures/lib/util/InlineKt
            *L
            1#1,46:1
            10#2,8:47
            *E
            *S KotlinDebug
            *F
            + 1 OrderService.kt
            fixtures/app/domain/OrderService
            *L
            44#1:47,8
            *E
        """.trimIndent()
        val inlined = InlinedLines.parse(smap)!!
        assertEquals(44, inlined.callSite(47))
        assertEquals(44, inlined.callSite(54))
        assertEquals(null, inlined.callSite(46))
        assertEquals(null, InlinedLines.parse("SMAP\nA.kt\nKotlin\n*S Kotlin\n*F\n+ 1 A.kt\nA\n*L\n1#1,5:1\n*E\n"), "no code was inlined")
    }

    private val sources: List<File> = System.getProperty("byterails.fixtureSources")
        ?.split(File.pathSeparator)?.map(::File)?.filter { it.isDirectory }
        ?: error("system property byterails.fixtureSources is not set; run the tests through Gradle")

    private val located = Byterails.check(Fixtures.rules(), Fixtures.classDirs, sources).violations

    private fun at(file: String): List<Pair<Int?, String>> =
        located.filter { it.sourceFile?.endsWith("/$file") == true }.map { it.source?.line to "${it.kind} ${it.source?.form} ${it.source?.text}" }

    @Test
    fun `with the sources a reference violation is the import that brings the type in`() {
        assertEquals(
            listOf(
                4 to "EXCLUSIVE IMPORT import fixtures.lib.jooq.DSLContext",
                5 to "DENIED IMPORT import fixtures.lib.persistence.EntityManager",
                6 to "DENIED IMPORT import fixtures.lib.persistence.PersistenceException",
                7 to "NOT_ALLOWED IMPORT import fixtures.lib.util.timed",
                8 to "EXCLUSIVE IMPORT import fixtures.lib.web.RestTemplate",
                22 to "NOT_ALLOWED USE java.io.PrintStream",
            ),
            at("fixtures/app/domain/OrderService.kt"),
        )
        val template = located.single { it.source?.text == "import fixtures.lib.web.RestTemplate" && it.sourceFile!!.endsWith("OrderService.kt") }
        assertEquals(
            setOf("fixtures.app.domain.OrderService", "fixtures.app.domain.OrderService\$later\$fetch\$1"),
            template.occurrences.map { it.className.name }.toSet(),
            "the class, its lambdas and its suspend lambdas share one import",
        )
        val timed = located.single { it.source?.text == "import fixtures.lib.util.timed" }
        assertEquals("fixtures.lib.util.Timer", timed.target?.name, "the body of an inline function comes with the import of the function")
    }

    @Test
    fun `a wildcard import and a name written out in full are violations at their own lines`() {
        assertEquals(
            listOf(
                3 to "EXCLUSIVE IMPORT import fixtures.lib.web.*",
                9 to "DENIED QUALIFIED fixtures.lib.persistence.EntityManager",
            ),
            at("fixtures/app/domain/Invoice.kt"),
        )
        val point = located.single { it.source?.text == "import fixtures.lib.jooq.DSLContext" && it.sourceFile!!.endsWith("JavaUser.java") }
        assertEquals(7, point.source?.line)
        assertEquals("fixtures.app.javainterop.JavaUser\$Point", point.className.name, "the nested record uses what the file imports")
    }

    @Test
    fun `a class as a whole stands at its package statement, a misnamed one at its declaration`() {
        val stray = located.single { it.kind == ViolationKind.UNDECLARED_PACKAGE }
        assertEquals(SourceRef(1, SourceForm.PACKAGE, "fixtures.undeclared"), stray.source)
        val naming = located.filter { it.kind == ViolationKind.NAMING }.associate { it.className.simpleName to it.source?.line }
        assertEquals(mapOf("HelpersKt" to 3, "Wrong" to 14, "Whatever" to 12), naming, "a file facade has no declaration and stands at its first line")
        assertTrue(located.all { it.sourceFile!!.startsWith("/") && it.source?.line != null }, "every violation names its file by full path, and a line")
    }

    private val dir = Files.createTempDirectory("byterails-locator").toFile().canonicalFile

    private fun source(path: String, text: String): String = File(dir, path).apply { parentFile.mkdirs(); writeText(text.trimIndent() + "\n") }.path

    private fun cls(name: String, file: String, vararg uses: Pair<String, Int?>) = AnalyzedClass(
        ClassName.fromDotted(name), file, 0, emptyList(),
        uses.map { (target, line) -> Reference(ClassName.fromDotted(target), Site.Method("run", "()V"), line) },
        firstLine = 5,
    )

    private fun check(vararg classes: AnalyzedClass): List<Violation> = Checker(
        byterails {
            pkg("com.acme.domain") { deny("org.acme.db") }
        },
    ).check(classes.asSequence()).violations

    @Test
    fun `an import of a class covers its nested classes, and a static import covers the class`() {
        val file = source(
            "com/acme/domain/Order.java",
            """
            package com.acme.domain;

            import org.acme.db.Table;
            import static org.acme.db.Query.select;

            public class Order {}
            """,
        )
        val violations = check(
            cls("com.acme.domain.Order", file, "org.acme.db.Table" to 6, "org.acme.db.Table\$Column" to 7, "org.acme.db.Query" to 8),
            cls("com.acme.domain.Order\$Line", file, "org.acme.db.Table\$Column" to 9),
        )
        assertEquals(listOf(3 to "import org.acme.db.Table", 4 to "import static org.acme.db.Query.select"), violations.map { it.source?.line to it.source?.text })
        val table = violations.first()
        assertEquals("org.acme.db.Table", table.target?.name, "the type the import names, not a nested one")
        assertEquals(listOf("org.acme.db.Table", "org.acme.db.Table\$Column"), table.targets.map { it.name })
        assertEquals(setOf("com.acme.domain.Order", "com.acme.domain.Order\$Line"), table.occurrences.map { it.className.name }.toSet())
    }

    @Test
    fun `a type both imported and written out in full is a violation at each, and the import that fits best wins`() {
        val file = source(
            "com/acme/domain/Mixed.kt",
            """
            package com.acme.domain

            import org.acme.db.*
            import org.acme.db.Table

            class Mixed(val a: Table, val b: org.acme.db.Table, val c: org.acme.db.Row)
            """,
        )
        val violations = check(cls("com.acme.domain.Mixed", file, "org.acme.db.Table" to 6, "org.acme.db.Row" to 6))
        assertEquals(
            listOf(3 to "IMPORT import org.acme.db.*", 4 to "IMPORT import org.acme.db.Table", 6 to "QUALIFIED org.acme.db.Row", 6 to "QUALIFIED org.acme.db.Table"),
            violations.map { it.source?.line to "${it.source?.form} ${it.source?.text}" }.sortedBy { it.second }.sortedBy { it.first },
        )
        assertEquals("org.acme.db.Row", violations.single { it.source?.text == "import org.acme.db.*" }.target?.name, "the wildcard brings in what no better import names")
    }
}
