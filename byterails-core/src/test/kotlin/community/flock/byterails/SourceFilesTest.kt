package community.flock.byterails

import community.flock.byterails.analysis.AnalyzedClass
import community.flock.byterails.analysis.SourceFiles
import community.flock.byterails.model.ClassName
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals

class SourceFilesTest {

    private val dir = Files.createTempDirectory("byterails-sources").toFile().canonicalFile

    private fun source(path: String): String = File(dir, path).apply { parentFile.mkdirs(); writeText("") }.path

    private fun cls(name: String, file: String?) = AnalyzedClass(ClassName.fromDotted(name), file, 0, emptyList(), emptyList())

    @Test
    fun `a source file is named by its full path, found by the package of the class`() {
        val order = source("src/main/kotlin/com/acme/domain/Order.kt")
        source("src/main/kotlin/com/acme/infra/Order.kt")
        val sources = SourceFiles(listOf(File(dir, "src/main/kotlin"), File(dir, "src/main/java")))
        assertEquals(order, sources.resolve(cls("com.acme.domain.Order", "Order.kt")))
        assertEquals(order, sources.resolve(cls("com.acme.domain.Order\$Line", "Order.kt")))
    }

    @Test
    fun `a Kotlin layout that leaves out the root package is found by the directories it does have`() {
        val order = source("src/main/kotlin/domain/Order.kt")
        source("src/main/kotlin/infra/Order.kt")
        val helpers = source("src/main/kotlin/misc/Helpers.kt")
        val sources = SourceFiles(listOf(File(dir, "src/main/kotlin")))
        assertEquals(order, sources.resolve(cls("com.acme.domain.Order", "Order.kt")))
        assertEquals(helpers, sources.resolve(cls("com.acme.util.HelpersKt", "Helpers.kt")), "the only file of that name")
    }

    @Test
    fun `a file that is not found or not told apart keeps the name the class file carries`() {
        source("src/main/kotlin/a/Order.kt")
        source("src/main/kotlin/b/Order.kt")
        val sources = SourceFiles(listOf(File(dir, "src/main/kotlin")))
        assertEquals("Order.kt", sources.resolve(cls("com.acme.domain.Order", "Order.kt")))
        assertEquals("Gone.kt", sources.resolve(cls("com.acme.domain.Gone", "Gone.kt")))
        assertEquals(null, sources.resolve(cls("com.acme.domain.Order", null)))
        assertEquals("Order.kt", SourceFiles(emptyList()).resolve(cls("com.acme.domain.Order", "Order.kt")))
    }
}
