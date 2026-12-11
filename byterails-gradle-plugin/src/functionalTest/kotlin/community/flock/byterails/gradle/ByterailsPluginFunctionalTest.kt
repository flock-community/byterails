package community.flock.byterails.gradle

import org.gradle.testkit.runner.BuildResult
import org.gradle.testkit.runner.GradleRunner
import org.gradle.testkit.runner.TaskOutcome
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ByterailsPluginFunctionalTest {

    private val toolClasspath: String = System.getProperty("byterails.toolClasspath")
        ?: error("system property byterails.toolClasspath is not set; run through Gradle")

    private fun project(rules: String?, vararg sources: Pair<String, String>, extra: String = ""): File {
        val dir = Files.createTempDirectory("byterails-functional").toFile()
        File(dir, "settings.gradle.kts").writeText("rootProject.name = \"sample\"\n")
        val files = toolClasspath.split(File.pathSeparator).joinToString(", ") { "\"${it.replace("\\", "\\\\")}\"" }
        File(dir, "build.gradle.kts").writeText(
            """
            plugins {
                java
                id("community.flock.byterails")
            }

            byterails {
                toolClasspath.setFrom(files($files))
                $extra
            }
            """.trimIndent(),
        )
        if (rules != null) File(dir, "byterails.kts").writeText(rules.trimIndent())
        sources.forEach { (path, text) ->
            File(dir, "src/main/java/$path").apply { parentFile.mkdirs() }.writeText(text.trimIndent())
        }
        return dir
    }

    private fun runner(dir: File, vararg args: String): GradleRunner =
        GradleRunner.create()
            .withProjectDir(dir)
            .withPluginClasspath()
            .withArguments(listOf("byterailsCheck", "--configuration-cache", "--stacktrace") + args)

    /** A file of the project as the output names it: by its full path. */
    private fun path(dir: File, relative: String): String = File(dir.canonicalFile, relative).path

    private val rules = """
        byterails {
            allow("java.lang")
            pkg("com.acme.domain")
            pkg("com.acme.infra") {
                allow("com.acme.domain")
                exclusive("java.util")
            }
        }
    """

    private val domain = "com/acme/domain/Order.java" to """
        package com.acme.domain;

        public class Order {
            public String id() { return "1"; }
        }
    """

    private val infra = "com/acme/infra/OrderRepository.java" to """
        package com.acme.infra;

        import com.acme.domain.Order;
        import java.util.ArrayList;

        public class OrderRepository {
            private final ArrayList<Order> orders = new ArrayList<>();
            public void save(Order order) { orders.add(order); }
        }
    """

    private val offending = "com/acme/domain/OrderList.java" to """
        package com.acme.domain;

        import java.util.List;

        public class OrderList {
            private List<Order> orders;
        }
    """

    @Test
    fun `a clean project passes and the task is cacheable and up to date`() {
        val dir = project(rules, domain, infra)
        val first = runner(dir).build()
        assertEquals(TaskOutcome.SUCCESS, first.task(":byterailsCheck")?.outcome)
        assertTrue(first.output.contains("byterails: 0 violations in 2 classes, 2 packages"), first.output)
        assertTrue(File(dir, "build/reports/byterails/violations.json").isFile)

        val second = runner(dir).build()
        assertEquals(TaskOutcome.UP_TO_DATE, second.task(":byterailsCheck")?.outcome)
        assertTrue(second.output.contains("Reusing configuration cache") || second.output.contains("Configuration cache entry reused"), second.output)

        // A violation stands at the line of its import, which an edit of the source alone can move: the sources are inputs.
        File(dir, "src/main/java/${infra.first}").appendText("\n// the classes stay the same\n")
        val third = runner(dir).build()
        assertEquals(TaskOutcome.SUCCESS, third.task(":byterailsCheck")?.outcome)
    }

    @Test
    fun `the schema of byterails dsl is written for the editor, and is back after it is removed`() {
        val dir = project(rules, domain, infra)
        val schema = File(dir, "build/dsl/byterails.json")
        // Applying the plugin writes it: an IDE that imports the build runs no task of it
        GradleRunner.create().withProjectDir(dir).withPluginClasspath().withArguments("help", "--configuration-cache").build()
        val text = schema.readText()
        assertTrue(text.startsWith("{\n  \"root\": [\"byterails\"],\n"), text)
        assertTrue("\"hexagonalSpring\": { \"description\": " in text, text)

        val first = runner(dir).build()
        assertEquals(TaskOutcome.SUCCESS, first.task(":byterailsSchema")?.outcome)
        schema.delete()
        val second = runner(dir).build()
        assertTrue(second.output.contains("Reusing configuration cache") || second.output.contains("Configuration cache entry reused"), second.output)
        assertEquals(TaskOutcome.SUCCESS, second.task(":byterailsSchema")?.outcome)
        assertEquals(text, schema.readText())
        assertEquals(TaskOutcome.UP_TO_DATE, runner(dir).build().task(":byterailsSchema")?.outcome)
    }

    @Test
    fun `a violation fails the build with the documented message`() {
        val dir = project(rules, domain, infra, offending)
        val result: BuildResult = runner(dir).buildAndFail()
        assertEquals(TaskOutcome.FAILED, result.task(":byterailsCheck")?.outcome)
        assertTrue(result.output.contains("  EXCLUSIVE    uses java.util, which only com.acme.infra may use"), result.output)
        assertTrue(result.output.contains("rule     exclusive(\"java.util\") in pkg(\"com.acme.infra\") at ${path(dir, "byterails.kts")}:6"), result.output)
        assertTrue(result.output.contains("fix      move the code to com.acme.infra, or add exclusive(\"java.util\") to pkg(\"com.acme.domain\") to own it too"), result.output)
        assertTrue(result.output.contains("    ${path(dir, "src/main/java/com/acme/domain/OrderList.java")}:3  import java.util.List"), result.output)
        assertTrue(result.output.contains("byterails: 1 violation in 1 group, 3 classes, 2 packages"), result.output)
        assertTrue(result.output.contains("byterails: 1 violation, listed above; every reference is in ${path(dir, "build/reports/byterails/violations.json")}"), result.output)
    }

    @Test
    fun `a declarative byterails dsl is found like a byterails kts and holds the same rules`() {
        val dir = project(null, domain, infra, offending)
        File(dir, "byterails.dsl").writeText(rules.trimIndent())
        val result = runner(dir).buildAndFail()
        assertTrue(result.output.contains("rule     exclusive(\"java.util\") in pkg(\"com.acme.infra\") at ${path(dir, "byterails.dsl")}:6"), result.output)
        assertTrue(result.output.contains("byterails: 1 violation in 1 group, 3 classes, 2 packages"), result.output)

        // The file is an input: a change of the rules runs the check again.
        File(dir, "byterails.dsl").writeText(rules.trimIndent().replace("pkg(\"com.acme.domain\")", "pkg(\"com.acme.domain\") { exclusive(\"java.util\") }"))
        val shared = runner(dir).build()
        assertEquals(TaskOutcome.SUCCESS, shared.task(":byterailsCheck")?.outcome)
    }

    @Test
    fun `Kotlin code in a byterails dsl fails the build and names the script variant`() {
        val dir = project(null, domain)
        File(dir, "byterails.dsl").writeText("val shared = \"java.lang\"\nbyterails { allow(shared) }\n")
        val result = runner(dir).buildAndFail()
        assertTrue(result.output.contains("${path(dir, "byterails.dsl")}:1:1: 'val' is Kotlin code"), result.output)
        assertTrue(result.output.contains("name the file byterails.kts to program in it"), result.output)
    }

    @Test
    fun `a project with both a byterails kts and a byterails dsl is asked to keep one`() {
        val dir = project(rules, domain)
        File(dir, "byterails.dsl").writeText(rules.trimIndent())
        val result = runner(dir).buildAndFail()
        assertTrue(result.output.contains("holds both byterails.kts and byterails.dsl; keep one of them"), result.output)
    }

    @Test
    fun `violations that fail the build are logged as errors, so a quiet build still shows the cause`() {
        val dir = project(rules, domain, infra, offending)
        val failing = runner(dir, "--quiet").buildAndFail()
        assertTrue(failing.output.contains("  EXCLUSIVE    uses java.util, which only com.acme.infra may use"), failing.output)
        assertTrue(failing.output.contains("byterails: 1 violation in 1 group, 3 classes, 2 packages"), failing.output)
        val reportOnly = runner(dir, "--quiet", "-Pbyterails.reportOnly=true").build()
        assertTrue(!reportOnly.output.contains("EXCLUSIVE"), "a report-only run fails nothing and logs at the usual level: " + reportOnly.output)
    }

    @Test
    fun `an allow no class uses is a warning, logged at the warn level`() {
        val dir = project(
            """
            byterails {
                allow("java.lang")
                allow("java.time")
                pkg("com.acme.domain")
                pkg("com.acme.infra") {
                    allow("com.acme.domain")
                    exclusive("java.util")
                }
            }
            """,
            domain, infra,
        )
        val result = runner(dir, "--warn").build()
        assertEquals(TaskOutcome.SUCCESS, result.task(":byterailsCheck")?.outcome)
        assertTrue(
            result.output.contains(
                "byterails: warning: ${path(dir, "byterails.kts")}:3: allow(\"java.time\") in the root block is never used: " +
                    "no class it applies to references java.time, so it has no effect and can be removed",
            ),
            result.output,
        )
        assertTrue(!result.output.contains("byterails: 0 violations"), "the summary stays at the lifecycle level: " + result.output)
    }

    @Test
    fun `in a build whose projects check their own classes, an allow another project may use is not reported`() {
        val dir = Files.createTempDirectory("byterails-functional").toFile()
        File(dir, "settings.gradle.kts").writeText("rootProject.name = \"sample\"\ninclude(\"domain\", \"infra\")\n")
        val files = toolClasspath.split(File.pathSeparator).joinToString(", ") { "\"${it.replace("\\", "\\\\")}\"" }
        for (name in listOf("domain", "infra")) {
            File(dir, "$name/build.gradle.kts").apply { parentFile.mkdirs() }.writeText(
                """
                plugins {
                    java
                    id("community.flock.byterails")
                }

                byterails {
                    toolClasspath.setFrom(files($files))
                }
                """.trimIndent(),
            )
        }
        File(dir, "byterails.kts").writeText(rules.trimIndent())
        File(dir, "domain/src/main/java/${domain.first}").apply { parentFile.mkdirs() }.writeText(domain.second.trimIndent())
        File(dir, "infra/src/main/java/${infra.first}").apply { parentFile.mkdirs() }.writeText(infra.second.trimIndent())
        File(dir, "infra/src/main/java/com/acme/domain/Order.java").apply { parentFile.mkdirs() }.writeText(domain.second.trimIndent())
        val result = runner(dir).build()
        assertEquals(TaskOutcome.SUCCESS, result.task(":domain:byterailsCheck")?.outcome, result.output)
        assertTrue(!result.output.contains("is never used"), "the domain project has no class of com.acme.infra, whose allows the infra project uses: " + result.output)
    }

    @Test
    fun `verbose prints every reference and the rules in effect, and --info shows the same lines`() {
        val dir = project(rules, domain, infra, offending)
        val verbose = runner(dir, "-Pbyterails.verbose=true").buildAndFail()
        assertTrue(verbose.output.contains("byterails: rules    ${path(dir, "byterails.kts")}"), verbose.output)
        assertTrue(verbose.output.contains("byterails: build    no base package, slices or modules"), verbose.output)
        assertTrue(
            verbose.output.contains("byterails: EXCLUSIVE    ${path(dir, "src/main/java/com/acme/domain/OrderList.java")}:3  import java.util.List; exclusive(\"java.util\") in pkg(\"com.acme.infra\") at ${path(dir, "byterails.kts")}:6"),
            verbose.output,
        )
        assertTrue(verbose.output.contains("byterails:              ${path(dir, "src/main/java/com/acme/domain/OrderList.java")}  com.acme.domain.OrderList.orders uses java.util.List"), verbose.output)
        assertTrue(verbose.output.contains("byterails: rules of com.acme.domain: pkg(\"com.acme.domain\") at ${path(dir, "byterails.kts")}:3"), verbose.output)
        assertTrue(verbose.output.contains("byterails:   allow(\"java.lang\") at the top of ${path(dir, "byterails.kts")}:2"), verbose.output)
        assertTrue(verbose.output.contains("byterails: 1 violation, listed above; every reference is in ${path(dir, "build/reports/byterails/violations.json")} and in the output of -Pbyterails.verbose=true"), verbose.output)

        val quiet = runner(dir).buildAndFail()
        assertTrue(!quiet.output.contains("byterails: rules    "), quiet.output)
        val info = runner(dir, "--info").buildAndFail()
        assertTrue(info.output.contains("byterails: rules    ${path(dir, "byterails.kts")}"), info.output)
        assertTrue(info.output.contains("com.acme.domain.OrderList.orders uses java.util.List"), info.output)
    }

    @Test
    fun `report-only mode keeps the build green`() {
        val dir = project(rules, domain, infra, offending)
        val result = runner(dir, "-Pbyterails.reportOnly=true").build()
        assertEquals(TaskOutcome.SUCCESS, result.task(":byterailsCheck")?.outcome)
        assertTrue(result.output.contains("byterails: 1 violation in 1 group, 3 classes, 2 packages"), result.output)
        val report = File(dir, "build/reports/byterails/violations.json").readText()
        assertTrue(report.contains("\"kind\": \"EXCLUSIVE\""), report)
    }

    @Test
    fun `basePackage makes the rules file relative to the project's root package`() {
        val dir = project(
            """
            byterails {
                allow("java.lang")
                pkg("domain")
                pkg("infra") {
                    allow("domain")
                    exclusive("java.util")
                }
            }
            """,
            domain, infra, offending,
            extra = "basePackage.set(\"com.acme\")",
        )
        val result = runner(dir).buildAndFail()
        assertTrue(result.output.contains("  EXCLUSIVE    uses java.util, which only com.acme.infra may use"), result.output)
        assertTrue(result.output.contains("byterails: 1 violation in 1 group, 3 classes, 2 packages"), result.output)
        assertTrue(!result.output.contains("UNDECLARED"), result.output)
    }

    @Test
    fun `slices are configured in the build and the rules file describes one slice`() {
        val dir = project(
            """
            byterails {
                allow("java.lang")
                slice {
                    exported("api")
                    pkg("api")
                    pkg("domain") { allow("api") }
                }
            }
            """,
            "com/acme/sales/api/SalesApi.java" to """
                package com.acme.sales.api;
                public class SalesApi { public String id() { return "s"; } }
            """,
            "com/acme/sales/domain/Sale.java" to """
                package com.acme.sales.domain;
                public class Sale { com.acme.sales.api.SalesApi api; }
            """,
            "com/acme/billing/domain/Invoice.java" to """
                package com.acme.billing.domain;
                public class Invoice {
                    com.acme.sales.api.SalesApi allowedThroughExport;
                    com.acme.sales.domain.Sale notAllowed;
                }
            """,
            extra = "basePackage.set(\"com.acme\")\n    slices.set(listOf(\"sales\", \"billing\"))",
        )
        val result = runner(dir).buildAndFail()
        assertTrue(result.output.contains("  NOT ALLOWED  uses com.acme.sales.domain, which no rule allows"), result.output)
        assertTrue(result.output.contains("Invoice.java:4  com.acme.sales.domain.Sale written out in full"), result.output)
        assertTrue(!result.output.contains("allowedThroughExport"), "the exported api is allowed: " + result.output)
        assertTrue(result.output.contains("may use  com.acme.billing.api, com.acme.sales.api, java.lang"), result.output)
        assertTrue(result.output.contains("fix      add allow(\"sales.domain\") to pkg(\"billing.domain\")"), result.output)
        assertTrue(result.output.contains("byterails: 1 violation in 1 group, 3 classes, 3 packages"), result.output)
    }

    @Test
    fun `slicePattern puts the slices inside the layers, with the same slice block`() {
        val dir = project(
            """
            byterails {
                allow("java.lang")
                slice {
                    exported("api")
                    pkg("api")
                    pkg("domain") { allow("api") }
                }
            }
            """,
            "com/acme/api/sales/SalesApi.java" to """
                package com.acme.api.sales;
                public class SalesApi { public String id() { return "s"; } }
            """,
            "com/acme/domain/sales/Sale.java" to """
                package com.acme.domain.sales;
                public class Sale { com.acme.api.sales.SalesApi api; }
            """,
            "com/acme/domain/billing/Invoice.java" to """
                package com.acme.domain.billing;
                public class Invoice {
                    com.acme.api.sales.SalesApi allowedThroughExport;
                    com.acme.domain.sales.Sale notAllowed;
                }
            """,
            extra = "basePackage.set(\"com.acme\")\n    slices.set(listOf(\"sales\", \"billing\"))\n    slicePattern.set(\"{pkg}.{slice}\")",
        )
        val result = runner(dir, "-Pbyterails.verbose=true").buildAndFail()
        assertTrue(result.output.contains("byterails: build    base package com.acme; slices sales, billing; slice pattern {pkg}.{slice}"), result.output)
        assertTrue(result.output.contains("byterails: slice com.acme.billing: 1 violation in 1 package"), result.output)
        assertTrue(result.output.contains("  NOT ALLOWED  uses com.acme.domain.sales, which no rule allows"), result.output)
        assertTrue(result.output.contains("Invoice.java:4  com.acme.domain.sales.Sale written out in full"), result.output)
        assertTrue(!result.output.contains("allowedThroughExport"), "the exported api is allowed: " + result.output)
        assertTrue(result.output.contains("may use  com.acme.api.billing, com.acme.api.sales, java.lang"), result.output)
        assertTrue(result.output.contains("fix      add allow(\"domain.sales\") to pkg(\"domain.billing\")"), result.output)
        assertTrue(result.output.contains("byterails: 1 violation in 1 group, 3 classes, 3 packages"), result.output)

        val wrong = project(rules, domain, extra = "slicePattern.set(\"{layer}.{slice}\")")
        val refused = runner(wrong).buildAndFail()
        assertTrue(refused.output.contains("the slice pattern \"{layer}.{slice}\" is not known; it is \"{slice}.{pkg}\" or \"{pkg}.{slice}\"; did you mean \"{pkg}.{slice}\"?"), refused.output)
    }

    @Test
    fun `a module lays out its slices like the root project unless it says otherwise`() {
        val dir = Files.createTempDirectory("byterails-layers").toFile()
        val files = toolClasspath.split(File.pathSeparator).joinToString(", ") { "\"${it.replace("\\", "\\\\")}\"" }
        File(dir, "settings.gradle.kts").writeText("rootProject.name = \"sample\"\ninclude(\"orders\")\n")
        File(dir, "build.gradle.kts").writeText(
            """
            plugins {
                id("community.flock.byterails")
            }

            byterails {
                toolClasspath.setFrom(files($files))
                basePackage.set("com.acme")
                slicePattern.set("{pkg}.{slice}")
            }
            """.trimIndent(),
        )
        File(dir, "byterails.kts").writeText("byterails {\n    allow(\"java.lang\")\n}\n")
        val orders = File(dir, "orders").apply { mkdirs() }
        File(orders, "build.gradle.kts").writeText(
            """
            plugins {
                java
                id("community.flock.byterails")
            }

            byterails {
                toolClasspath.setFrom(files($files))
                module.set("orders")
                slices.set(listOf("eu", "us"))
            }
            """.trimIndent(),
        )
        File(orders, "byterails.kts").writeText(
            """
            byterails {
                slice {
                    pkg("domain")
                    pkg("application") { allow("domain") }
                }
            }
            """.trimIndent(),
        )
        mapOf(
            "com/acme/orders/domain/eu/Order.java" to "package com.acme.orders.domain.eu; public class Order {}",
            "com/acme/orders/application/eu/Ship.java" to "package com.acme.orders.application.eu; public class Ship { com.acme.orders.domain.eu.Order order; }",
            "com/acme/orders/application/us/Ship.java" to "package com.acme.orders.application.us; public class Ship { com.acme.orders.domain.eu.Order order; }",
        ).forEach { (path, text) -> File(orders, "src/main/java/$path").apply { parentFile.mkdirs() }.writeText(text) }

        val result = runner(dir, "--continue").buildAndFail()
        val output = result.output
        assertEquals(TaskOutcome.FAILED, result.task(":orders:byterailsCheck")?.outcome, output)
        assertTrue(output.contains("byterails: slice com.acme.orders.us: 1 violation in 1 package"), output)
        assertTrue(output.contains("  NOT ALLOWED  uses com.acme.orders.domain.eu, which no rule allows"), output)
        assertTrue(output.contains("byterails: 1 violation in 1 group, 3 classes, 3 packages"), output)

        // With {slice}.{pkg} there are no slices where the classes lie, so the module root, which covers the module, holds them all.
        File(orders, "build.gradle.kts").appendText("\nbyterails { slicePattern.set(\"{slice}.{pkg}\") }\n")
        val slicesOnTop = runner(dir).build()
        assertEquals(TaskOutcome.SUCCESS, slicesOnTop.task(":orders:byterailsCheck")?.outcome, "the module's own setting wins: " + slicesOnTop.output)
    }

    @Test
    fun `default rules work without a rules file`() {
        val dir = project(
            null,
            "com/acme/sales/domain/Sale.java" to """
                package com.acme.sales.domain;
                public class Sale { java.util.List<String> lines; java.math.BigDecimal total; java.net.URI viaTheJavaSet; }
            """,
            "com/acme/sales/domain/Leak.java" to """
                package com.acme.sales.domain;
                public class Leak { com.acme.sales.Gateway gateway; }
            """,
            "com/acme/sales/Gateway.java" to """
                package com.acme.sales;
                public class Gateway {}
            """,
            extra = "basePackage.set(\"com.acme\")\n    slices.set(listOf(\"sales\"))\n    baseRules.set(listOf(\"java\"))\n    defaultRules.set(listOf(\"hexagonal\"))",
        )
        val result = runner(dir).buildAndFail()
        assertTrue(result.output.contains("  NOT ALLOWED  uses com.acme.sales, which no rule allows"), result.output)
        assertTrue(result.output.contains("declared pkg(\"com.acme.sales.domain\") from the hexagonal rule set, isolated"), result.output)
        assertTrue(result.output.contains("may use  [hexagonal], [java]"), result.output)
        assertTrue(result.output.contains("Leak.java:2  com.acme.sales.Gateway written out in full"), result.output)
        assertTrue(!result.output.contains("viaTheJavaSet"), "the java base rules reach the isolated domain: " + result.output)
        assertTrue(result.output.contains("byterails: [hexagonal] stands for the language baseline: kotlin, org.jetbrains.annotations, java.lang, java.util, java.time, java.math, java.text"), result.output)
        assertTrue(result.output.contains("byterails: 1 violation in 1 group, 3 classes, 2 packages"), result.output)

        val without = project(null, "com/acme/sales/domain/Sale.java" to "package com.acme.sales.domain; public class Sale {}")
        val missing = runner(without).buildAndFail()
        assertTrue(missing.output.contains("does not exist and no baseRules or defaultRules are set"), missing.output)
    }

    /** A build with modules: the root project sets the base package, three subprojects, two of them modules. */
    private fun modularProject(): File {
        val dir = Files.createTempDirectory("byterails-modules").toFile()
        val files = toolClasspath.split(File.pathSeparator).joinToString(", ") { "\"${it.replace("\\", "\\\\")}\"" }
        File(dir, "settings.gradle.kts").writeText("rootProject.name = \"sample\"\ninclude(\"common\", \"orders\", \"customers\", \"billing\")\n")
        File(dir, "build.gradle.kts").writeText(
            """
            plugins {
                id("community.flock.byterails")
            }

            byterails {
                toolClasspath.setFrom(files($files))
                basePackage.set("com.acme")
            }
            """.trimIndent(),
        )
        fun subproject(name: String, module: String?, dependency: String?, rules: String?, vararg sources: Pair<String, String>) {
            val project = File(dir, name).apply { mkdirs() }
            File(project, "build.gradle.kts").writeText(
                """
                plugins {
                    java
                    id("community.flock.byterails")
                }

                byterails {
                    toolClasspath.setFrom(files($files))
                    ${if (module != null) "module.set(\"$module\")" else ""}
                }

                dependencies {
                    ${if (dependency != null) "implementation(project(\":$dependency\"))" else ""}
                }
                """.trimIndent(),
            )
            if (rules != null) File(project, "byterails.kts").writeText(rules.trimIndent())
            sources.forEach { (path, text) ->
                File(project, "src/main/java/$path").apply { parentFile.mkdirs() }.writeText(text.trimIndent())
            }
        }
        File(dir, "byterails.kts").writeText(
            """
            byterails {
                allow("java.lang")
                pkg("common")
            }
            """.trimIndent(),
        )
        subproject(
            "common", null, null, null,
            "com/acme/common/Money.java" to "package com.acme.common; public class Money { public long cents() { return 0; } }",
            "com/acme/orders/Stray.java" to "package com.acme.orders; public class Stray {}",
        )
        subproject(
            "orders", "orders", "common",
            """
            byterails {
                exported("api")
                allow("common")
                pkg("api")
                pkg("domain") {
                    allow("api")
                    exclusive("java.util")
                }
            }
            """,
            "com/acme/orders/api/OrderApi.java" to "package com.acme.orders.api; public interface OrderApi { String id(); }",
            "com/acme/orders/domain/Order.java" to """
                package com.acme.orders.domain;
                public class Order implements com.acme.orders.api.OrderApi {
                    java.util.List<com.acme.common.Money> lines;
                    public String id() { return "1"; }
                }
            """,
        )
        subproject(
            "customers", "customers", "orders",
            """
            byterails {
                pkg("domain")
            }
            """,
            "com/acme/customers/domain/Customer.java" to """
                package com.acme.customers.domain;
                public class Customer {
                    com.acme.orders.api.OrderApi api;
                    com.acme.orders.domain.Order order;
                    java.util.List<String> names;
                }
            """,
            "com/acme/shared/Misplaced.java" to "package com.acme.shared; public class Misplaced {}",
        )
        subproject("billing", null, null, "byterails {\n    pkg(\"domain\")\n}\n", "com/acme/billing/domain/Invoice.java" to "package com.acme.billing.domain; public class Invoice {}")
        return dir
    }

    @Test
    fun `modules have their own rules files, see each other through exports and keep their classes in their package`() {
        val dir = modularProject()
        val result = runner(dir, "--continue").buildAndFail()
        val output = result.output
        assertEquals(TaskOutcome.SUCCESS, result.task(":orders:byterailsCheck")?.outcome, output)
        assertEquals(TaskOutcome.SUCCESS, result.task(":byterailsCheck")?.outcome, "the root project has no classes and validates the whole configuration: " + output)

        assertEquals(TaskOutcome.FAILED, result.task(":customers:byterailsCheck")?.outcome, output)
        assertTrue(output.contains("  NOT ALLOWED  uses com.acme.orders.domain, which no rule allows"), output)
        assertTrue(output.contains("Customer.java:4  com.acme.orders.domain.Order written out in full"), output)
        assertTrue(output.contains("may use  com.acme.orders.api, java.lang"), output)
        assertTrue(!output.contains("uses OrderApi"), "the exported api package is allowed: " + output)
        assertTrue(output.contains("  EXCLUSIVE    uses java.util, which only com.acme.orders.domain may use"), output)
        assertTrue(output.contains("Customer.java:5  java.util.List written out in full"), output)
        assertTrue(output.contains("rule     exclusive(\"java.util\") in pkg(\"com.acme.orders.domain\") at ${path(dir, "orders/byterails.kts")}:7"), output)
        assertTrue(output.contains("  WRONG MODULE is compiled in module \"customers\" but lies outside its package com.acme.customers"), output)
        assertTrue(output.contains("    ${path(dir, "customers/src/main/java/com/acme/shared/Misplaced.java")}:1  Misplaced"), output)

        assertEquals(TaskOutcome.FAILED, result.task(":common:byterailsCheck")?.outcome, output)
        assertTrue(output.contains("  WRONG MODULE belongs to module \"orders\", which owns com.acme.orders, but is compiled outside the modules"), output)
        assertTrue(output.contains("    ${path(dir, "common/src/main/java/com/acme/orders/Stray.java")}:1  Stray"), output)

        assertEquals(TaskOutcome.FAILED, result.task(":billing:byterailsCheck")?.outcome, output)
        assertTrue(output.contains("is a module rules file, but the project sets no module name"), output)

        val report = File(dir, "customers/build/reports/byterails/violations.json").readText()
        assertTrue(report.contains("\"module\": \"customers\""), report)
        assertTrue(report.contains("\"kind\": \"WRONG_MODULE\""), report)
    }

    @Test
    fun `a broken rules file fails before any class is read`() {
        val dir = project(
            """
            byterails {
                pkg("com.acme.a") { exclusive("java.util") }
                pkg("com.acme.b") { exclusive("java.util.concurrent") }
            }
            """,
            domain,
        )
        val result = runner(dir).buildAndFail()
        assertTrue(result.output.contains("byterails: 1 problem in ${path(dir, "byterails.kts")}"), result.output)
        assertTrue(
            result.output.contains("${path(dir, "byterails.kts")}:3: exclusive(\"java.util.concurrent\") in pkg(\"com.acme.b\") clashes with exclusive(\"java.util\") in pkg(\"com.acme.a\") at ${path(dir, "byterails.kts")}:2; packages can share the same prefix, not overlapping ones"),
            result.output,
        )
        assertTrue(result.output.contains("      pkg(\"com.acme.b\") { exclusive(\"java.util.concurrent\") }"), result.output)
    }
}
