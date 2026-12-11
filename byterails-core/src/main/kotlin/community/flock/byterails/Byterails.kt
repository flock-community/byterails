package community.flock.byterails

import community.flock.byterails.analysis.ClassDirScanner
import community.flock.byterails.analysis.SourceFiles
import community.flock.byterails.check.CheckResult
import community.flock.byterails.check.Checker
import community.flock.byterails.declarative.DeclarativeRules
import community.flock.byterails.model.ConfigException
import community.flock.byterails.model.ConfigPhase
import community.flock.byterails.model.ConfigProblem
import community.flock.byterails.model.ModuleRules
import community.flock.byterails.model.RuleSet
import community.flock.byterails.model.Severity
import community.flock.byterails.model.SlicePattern
import community.flock.byterails.model.withBasePackage
import community.flock.byterails.model.withModules
import community.flock.byterails.rules.withBaseRules
import community.flock.byterails.rules.withDefaultRules
import community.flock.byterails.model.withSlices
import community.flock.byterails.report.ConsoleReporter
import community.flock.byterails.report.JsonReporter
import community.flock.byterails.report.VerboseReporter
import community.flock.byterails.script.RulesLoader
import community.flock.byterails.script.ScriptLoader
import community.flock.byterails.validation.RuleSetValidator
import java.io.File
import java.util.function.Consumer

/** The library entry points: load a rules file, validate a rule set, check class directories. */
object Byterails {

    /**
     * Loads and validates a rules file: a `byterails.kts` script, or a declarative `byterails.dsl`.
     *
     * @param basePackage an optional package every declaration in the file is relative to; see [withBasePackage].
     * @param slices the slices the file's `slice { }` block applies to, relative to the base package; see [withSlices].
     * @param defaultRules ids of the default rule sets, the architecture templates, see `DefaultRuleSet`.
     * @param baseRules ids of the base rule sets, which reach every package, see `BaseRuleSet`. With a
     *   default or a base rule set the rules file may be absent.
     * @param slicePattern where the packages of a slice lie: `com.acme.orders.domain` for `{slice}.{pkg}`,
     *   the default, or `com.acme.domain.orders` for `{pkg}.{slice}`.
     */
    fun load(
        rulesFile: File?,
        scriptCacheDir: File? = null,
        basePackage: String? = null,
        slices: List<String>? = null,
        defaultRules: List<String>? = null,
        baseRules: List<String>? = null,
        slicePattern: SlicePattern = SlicePattern.SLICE_PKG,
    ): Loaded = load(rulesFile, scriptCacheDir, basePackage, slices, defaultRules, emptyList(), null, null, baseRules, slicePattern)

    /**
     * Loads and validates the rules of a build with modules: the root rules file plus the rules
     * file of every module, for a check of the classes of [module].
     *
     * @param modules every module of the build, this one included; see [ModuleConfiguration].
     * @param module the module whose classes are checked, or null for a project outside the modules.
     * @param rootDir the root directory of the build. Rules files are named by their full path in
     *   locations and messages, so a violation says which rules file it means.
     * @param slicePattern the pattern of the slices of the root rules file; a module's slices have the
     *   pattern its [ModuleConfiguration] names.
     */
    fun load(
        rulesFile: File?,
        scriptCacheDir: File?,
        basePackage: String?,
        slices: List<String>?,
        defaultRules: List<String>?,
        modules: List<ModuleConfiguration>,
        module: String?,
        rootDir: File?,
        baseRules: List<String>? = null,
        slicePattern: SlicePattern = SlicePattern.SLICE_PKG,
    ): Loaded {
        fun displayName(file: File) = displayName(file, rootDir)
        val defaults = defaultRules.orEmpty().filter { it.isNotBlank() }
        val bases = baseRules.orEmpty().filter { it.isNotBlank() }
        val fromFile = when {
            rulesFile != null && rulesFile.isFile -> RulesLoader.load(rulesFile, scriptCacheDir, displayName(rulesFile))
            defaults.isNotEmpty() || bases.isNotEmpty() || modules.isNotEmpty() -> RuleSet(emptyList(), emptyList())
            rulesFile == null -> throw ConfigException("no rules file is configured and no base or default rules are set; add a byterails.kts or a byterails.dsl, or set baseRules or defaultRules", phase = ConfigPhase.SETTINGS)
            else -> throw ConfigException("the rules file ${rulesFile.absoluteFile.normalize().path} does not exist", phase = ConfigPhase.SETTINGS)
        }
        val sliced = slices.orEmpty().any { it.isNotBlank() }
        val moduleRules = modules.map { configuration ->
            val file = configuration.rulesFile?.takeIf { it.isFile }
            val own = file?.let { RulesLoader.load(it, scriptCacheDir, displayName(it)) } ?: RuleSet(emptyList(), emptyList())
            val moduleSlices = configuration.slices.filter { it.isNotBlank() }
            ModuleRules(
                configuration.name,
                own.withBaseRules(configuration.baseRules).withDefaultRules(configuration.defaultRules, moduleSlices.isNotEmpty()),
                moduleSlices,
                configuration.slicePattern,
            )
        }
        val ruleSet = fromFile.withBaseRules(bases).withDefaultRules(defaults, sliced).withSlices(slices, slicePattern)
            .withModules(moduleRules, module).withBasePackage(basePackage)
        // Every problem of every file in one run, each with the line it is on.
        val files = (listOfNotNull(rulesFile?.takeIf { it.isFile }) + modules.mapNotNull { it.rulesFile?.takeIf { file -> file.isFile } })
            .associateBy { displayName(it) }
        val problems = ScriptLoader.attachSource(ruleSet.problems + RuleSetValidator.validate(ruleSet), files)
        val errors = problems.filter { it.severity == Severity.ERROR }
        if (errors.isNotEmpty()) throw ConfigException(errors)
        return Loaded(ruleSet, problems)
    }

    /** Validates a rule set, together with what the DSL found wrong while building it, and returns its warnings. */
    fun validate(ruleSet: RuleSet): List<ConfigProblem> {
        val problems = ruleSet.problems + RuleSetValidator.validate(ruleSet)
        val errors = problems.filter { it.severity == Severity.ERROR }
        if (errors.isNotEmpty()) throw ConfigException(errors)
        return problems
    }

    /**
     * Validates the rule set and checks every class file under [classDirs]. With the [sourceDirs] of the
     * classes a violation names its source file by full path and stands at the import, see `SourceLocator`;
     * without them it names the file by its name and stands at the first line that uses the type.
     *
     * @param allClasses true when [classDirs] hold every class the rules are checked against, so that an
     *   allow no class uses is reported as a warning; pass false when other class directories are checked
     *   against the same rules on their own, see [ByterailsRunner.ALL_CLASSES].
     */
    fun check(ruleSet: RuleSet, classDirs: Iterable<File>, sourceDirs: Iterable<File> = emptyList(), allClasses: Boolean = true): CheckResult {
        val warnings = validate(ruleSet)
        val sources = SourceFiles(sourceDirs)
        return Checker(ruleSet, warnings, allClasses).check(ClassDirScanner.scan(classDirs).map { it.copy(sourceFile = sources.resolve(it)) })
    }

    data class Loaded(val ruleSet: RuleSet, val warnings: List<ConfigProblem>)

    /**
     * How a rules file is named in locations and messages: its full path, which a console turns into a
     * link and which tells the files of a build with several apart.
     */
    @Suppress("UNUSED_PARAMETER")
    fun displayName(file: File, rootDir: File?): String = file.absoluteFile.normalize().path
}

/**
 * One module of the build, as the plugins configure it: its name, a package relative to the base
 * package; its own rules file, which may be absent; and the slices with their pattern, default rules
 * and base rules configured on the module's project, which apply under the module.
 */
data class ModuleConfiguration(
    val name: String,
    val rulesFile: File?,
    val slices: List<String> = emptyList(),
    val defaultRules: List<String> = emptyList(),
    val baseRules: List<String> = emptyList(),
    val slicePattern: SlicePattern = SlicePattern.SLICE_PKG,
)

/**
 * A JDK-types-only entry point for build tools that load the core in an isolated class loader.
 *
 * Returns the number of violations. Throws [ConfigException] for configuration errors.
 */
object ByterailsRunner {

    /** The option that names how the running tool turns verbose output on, for the lines that say what was left out. */
    const val VERBOSE_SWITCH = "verboseSwitch"

    /** The option that holds the ids of the base rule sets of the root project, a list of String. */
    const val BASE_RULES = "baseRules"

    /**
     * The option that holds the pattern of the root project's slices, a String: `{slice}.{pkg}`, the
     * default, or `{pkg}.{slice}`. The map of a module takes its own under the same key. A build tool can
     * look this field up to tell whether the core knows the setting.
     */
    const val SLICE_PATTERN = "slicePattern"

    /**
     * The option that holds the source directories of the classes, a list of File. With them a violation
     * names its source file by full path, which a console turns into a link, and stands at the line of
     * the import; without them it names the file by its name and stands at the first line that uses the type.
     */
    const val SOURCE_DIRS = "sourceDirs"

    /**
     * The option that says whether the classes of the run are every class checked against the rules
     * files, a Boolean: true for a build with one project to check. Then an allow that no class uses is a
     * warning wherever it stands; otherwise, and when the option is absent, only an allow that applies
     * within the module being checked can be, since the classes that use the others may be in another project.
     */
    const val ALL_CLASSES = "allClasses"

    /** The option that says whether the detail consumer reaches the user; informational. */
    const val VERBOSE = "verbose"

    /** The name of the schema of `byterails.dsl`, for the folder in which the language server looks for it. */
    const val SCHEMA_FILE = DeclarativeRules.SCHEMA_FILE

    /**
     * The schema of `byterails.dsl`, with which the language server of flock-community/dsl-lang checks and
     * completes the file: its keywords and the rule sets on the classpath, see [DeclarativeRules.schema].
     */
    @JvmStatic
    fun schema(): String = DeclarativeRules.schema()

    @JvmStatic
    fun run(
        rulesFile: File?,
        classDirs: List<File>,
        reportFile: File?,
        scriptCacheDir: File?,
        basePackage: String?,
        slices: List<String>?,
        defaultRules: List<String>?,
        out: Consumer<String>,
    ): Int = run(rulesFile, classDirs, reportFile, scriptCacheDir, basePackage, slices, defaultRules, null, null, null, out)

    /**
     * The entry point for a build with modules.
     *
     * @param rootDir the root directory of the build.
     * @param module the module whose classes [classDirs] hold, or null for a project outside the modules.
     * @param modules every module of the build, each a map with the keys `name` (a String), `rulesFile`
     *   (a File, or absent), `slices`, `defaultRules` and `baseRules` (lists of String, or absent) and `slicePattern`
     *   (a String, or absent); JDK types only, so a build tool can hand them across a class loader boundary.
     */
    @JvmStatic
    fun run(
        rulesFile: File?,
        classDirs: List<File>,
        reportFile: File?,
        scriptCacheDir: File?,
        basePackage: String?,
        slices: List<String>?,
        defaultRules: List<String>?,
        rootDir: File?,
        module: String?,
        modules: List<Map<String, Any?>>?,
        out: Consumer<String>,
    ): Int = run(rulesFile, classDirs, reportFile, scriptCacheDir, basePackage, slices, defaultRules, rootDir, module, modules, emptyMap(), out) { }

    /**
     * The entry point with the verbose stream.
     *
     * @param options [VERBOSE_SWITCH], how the running tool turns verbose output on (`--verbose`,
     *   `-Pbyterails.verbose=true`, `-Dbyterails.verbose=true`), [VERBOSE], whether [detail] is shown,
     *   [BASE_RULES], the base rule sets of the root project, [SLICE_PATTERN], the pattern of its slices,
     *   [SOURCE_DIRS], where the sources of the classes lie, and [ALL_CLASSES], whether the run sees every
     *   class checked against the rules.
     * @param out the lines every run prints: the grouped violations and the summary.
     * @param detail the verbose lines: the run's settings, every reference on one line with the names as
     *   the class file spells them, and the rules in effect for every package with a violation. The build
     *   tool decides whether the developer sees them.
     */
    @JvmStatic
    fun run(
        rulesFile: File?,
        classDirs: List<File>,
        reportFile: File?,
        scriptCacheDir: File?,
        basePackage: String?,
        slices: List<String>?,
        defaultRules: List<String>?,
        rootDir: File?,
        module: String?,
        modules: List<Map<String, Any?>>?,
        options: Map<String, Any?>,
        out: Consumer<String>,
        detail: Consumer<String>,
    ): Int {
        val configurations = modules.orEmpty().map { spec ->
            @Suppress("UNCHECKED_CAST")
            ModuleConfiguration(
                name = spec["name"] as? String ?: throw ConfigException("a module has no name"),
                rulesFile = spec["rulesFile"] as? File,
                slices = (spec["slices"] as? List<String>).orEmpty(),
                defaultRules = (spec["defaultRules"] as? List<String>).orEmpty(),
                baseRules = (spec["baseRules"] as? List<String>).orEmpty(),
                slicePattern = SlicePattern.parse(spec[SLICE_PATTERN] as? String),
            )
        }
        @Suppress("UNCHECKED_CAST")
        val baseRules = options[BASE_RULES] as? List<String>
        val slicePattern = SlicePattern.parse(options[SLICE_PATTERN] as? String)
        val currentModule = module?.takeIf { it.isNotBlank() }
        val loaded = Byterails.load(rulesFile, scriptCacheDir, basePackage, slices, defaultRules, configurations, currentModule, rootDir, baseRules, slicePattern)
        describeRun(rulesFile, classDirs, basePackage, slices, slicePattern, baseRules, defaultRules, rootDir, currentModule, configurations).forEach(detail::accept)
        @Suppress("UNCHECKED_CAST")
        val sources = SourceFiles((options[SOURCE_DIRS] as? List<File>).orEmpty())
        val classes = ClassDirScanner.scan(classDirs).map { it.copy(sourceFile = sources.resolve(it)) }
        val result = Checker(loaded.ruleSet, loaded.warnings, options[ALL_CLASSES] == true).check(classes)
        VerboseReporter.render(result).forEach(detail::accept)
        ConsoleReporter.render(result, options[VERBOSE_SWITCH] as? String ?: "--verbose").forEach(out::accept)
        if (reportFile != null) {
            reportFile.parentFile?.mkdirs()
            reportFile.writeText(JsonReporter.render(result))
        }
        return result.violations.size
    }

    /** The settings of the run, as three lines of the verbose output. */
    private fun describeRun(
        rulesFile: File?,
        classDirs: List<File>,
        basePackage: String?,
        slices: List<String>?,
        slicePattern: SlicePattern,
        baseRules: List<String>?,
        defaultRules: List<String>?,
        rootDir: File?,
        module: String?,
        modules: List<ModuleConfiguration>,
    ): List<String> {
        val files = listOfNotNull(rulesFile?.takeIf { it.isFile }) + modules.mapNotNull { it.rulesFile?.takeIf { file -> file.isFile } }
        val defaults = defaultRules.orEmpty().filter { it.isNotBlank() }
        val bases = baseRules.orEmpty().filter { it.isNotBlank() }
        val rules = listOfNotNull(
            files.takeIf { it.isNotEmpty() }?.joinToString(", ") { Byterails.displayName(it, rootDir) } ?: "no rules file",
            bases.takeIf { it.isNotEmpty() }?.let { "base rules ${it.joinToString(", ")}" },
            defaults.takeIf { it.isNotEmpty() }?.let { "default rules ${it.joinToString(", ")}" },
        )
        val build = listOfNotNull(
            basePackage?.takeIf { it.isNotBlank() }?.let { "base package $it" },
            slices.orEmpty().filter { it.isNotBlank() }.takeIf { it.isNotEmpty() }?.let {
                "slices ${it.joinToString(", ")}" + if (slicePattern == SlicePattern.SLICE_PKG) "" else "; slice pattern ${slicePattern.text}"
            },
            module?.let { "module $it" },
            modules.takeIf { it.isNotEmpty() }?.let { "modules ${it.joinToString(", ") { m -> m.name }}" },
        )
        return listOf(
            "byterails: rules    ${rules.joinToString("; ")}",
            "byterails: build    ${build.takeIf { it.isNotEmpty() }?.joinToString("; ") ?: "no base package, slices or modules"}",
            "byterails: classes  ${classDirs.joinToString(", ") { it.absoluteFile.normalize().path }}",
        )
    }
}
