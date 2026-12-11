package community.flock.byterails.cli

import community.flock.byterails.ByterailsRunner
import community.flock.byterails.model.ConfigException
import java.io.File
import kotlin.system.exitProcess

/**
 * `java -cp ... community.flock.byterails.cli.Main --rules byterails.kts --classes build/classes/kotlin/main [--classes ...] [--sources src/main/kotlin]
 * [--base-package com.acme] [--slices orders,customers] [--slice-pattern '{pkg}.{slice}'] [--base-rules kotlin] [--default-rules hexagonal] [--report build/byterails.json] [--cache build/byterails-cache]
 * [--report-only] [--partial] [--verbose]`
 *
 * `java -cp ... community.flock.byterails.cli.Main --schema build/dsl/byterails.json` writes the schema of `byterails.dsl`, with which the
 * language server of flock-community/dsl-lang checks and completes the file, and checks nothing.
 *
 * Exit status: 0 clean, 1 violations, 2 when the check could not run: a configuration or usage error, or an internal error.
 */
object Main {

    private const val ISSUES = "https://github.com/flock-community/byterails/issues"

    @JvmStatic
    fun main(args: Array<String>) {
        var rules: File? = null
        val classes = mutableListOf<File>()
        var report: File? = null
        var cache: File? = null
        val sources = mutableListOf<File>()
        var basePackage: String? = null
        var slices: List<String>? = null
        var slicePattern: String? = null
        var baseRules: List<String>? = null
        var defaultRules: List<String>? = null
        var reportOnly = false
        var verbose = false
        var partial = false
        var i = 0
        while (i < args.size) {
            when (val arg = args[i]) {
                "--rules" -> rules = File(args.getOrNull(++i) ?: usage("--rules needs a file"))
                "--classes" -> classes += (args.getOrNull(++i) ?: usage("--classes needs a directory")).split(File.pathSeparator).map(::File)
                "--report" -> report = File(args.getOrNull(++i) ?: usage("--report needs a file"))
                "--sources" -> sources += (args.getOrNull(++i) ?: usage("--sources needs a directory")).split(File.pathSeparator).map(::File)
                "--cache" -> cache = File(args.getOrNull(++i) ?: usage("--cache needs a directory"))
                "--base-package" -> basePackage = args.getOrNull(++i) ?: usage("--base-package needs a package")
                "--slices" -> slices = (args.getOrNull(++i) ?: usage("--slices needs a comma-separated list")).split(',')
                "--slice-pattern" -> slicePattern = args.getOrNull(++i) ?: usage("--slice-pattern needs {slice}.{pkg} or {pkg}.{slice}")
                "--base-rules" -> baseRules = (args.getOrNull(++i) ?: usage("--base-rules needs a comma-separated list")).split(',')
                "--default-rules" -> defaultRules = (args.getOrNull(++i) ?: usage("--default-rules needs a comma-separated list")).split(',')
                "--schema" -> {
                    val file = File(args.getOrNull(++i) ?: usage("--schema needs a file")).absoluteFile
                    file.parentFile?.mkdirs()
                    file.writeText(ByterailsRunner.schema())
                    exitProcess(0)
                }
                "--report-only" -> reportOnly = true
                "--verbose", "-v" -> verbose = true
                "--partial" -> partial = true
                "--help", "-h" -> usage(null)
                else -> usage("unknown argument $arg")
            }
            i++
        }
        if (rules == null && defaultRules == null && baseRules == null) usage("--rules, --base-rules or --default-rules is required")
        if (classes.isEmpty()) usage("--classes is required")
        val options = java.util.HashMap<String, Any?>()
        options[ByterailsRunner.VERBOSE_SWITCH] = "--verbose"
        options[ByterailsRunner.VERBOSE] = verbose
        options[ByterailsRunner.SOURCE_DIRS] = java.util.ArrayList(sources)
        options[ByterailsRunner.BASE_RULES] = baseRules?.let { java.util.ArrayList(it) }
        options[ByterailsRunner.SLICE_PATTERN] = slicePattern
        // A run reads every class checked against the rules, unless other runs check the rest of them.
        options[ByterailsRunner.ALL_CLASSES] = !partial
        val count = try {
            ByterailsRunner.run(rules, classes, report, cache, basePackage, slices, defaultRules, null, null, null, options, { println(it) }) { line ->
                if (verbose) println(line)
            }
        } catch (e: ConfigException) {
            System.err.println(e.message)
            if (verbose) e.printStackTrace()
            exitProcess(2)
        } catch (e: RuntimeException) {
            System.err.println("byterails: internal error: ${e.message ?: e.toString()}")
            System.err.println("  ${if (verbose) "the stack trace follows" else "run with --verbose for the stack trace"}; please report it at $ISSUES")
            if (verbose) e.printStackTrace()
            exitProcess(2)
        }
        exitProcess(if (count > 0 && !reportOnly) 1 else 0)
    }

    private fun usage(problem: String?): Nothing {
        if (problem != null) System.err.println("byterails: $problem")
        System.err.println(
            "usage: byterails --rules <byterails.kts|byterails.dsl> --classes <dir>[:<dir>...] [--sources <dir>[:<dir>...]] [--base-package <package>] [--slices <a,b>] [--slice-pattern <{slice}.{pkg}|{pkg}.{slice}>] [--base-rules <a,b>] [--default-rules <a,b>] " +
                "[--report <file>] [--cache <dir>] [--report-only] [--partial] [--verbose]\n" +
                "       byterails --schema <byterails.json>",
        )
        exitProcess(2)
    }
}
