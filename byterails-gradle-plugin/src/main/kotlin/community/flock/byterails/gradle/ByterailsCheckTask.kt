package community.flock.byterails.gradle

import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.FileTree
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Classpath
import org.gradle.api.tasks.IgnoreEmptyDirectories
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.LocalState
import org.gradle.api.tasks.Nested
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.api.tasks.util.PatternSet
import java.io.File

@CacheableTask
abstract class ByterailsCheckTask : DefaultTask() {

    @get:InputFile
    @get:Optional
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val rulesFile: RegularFileProperty

    /** The path the rules file was expected at, for the message when it is absent. */
    @get:Input
    abstract val rulesFileConfigured: Property<String>

    @get:InputFiles
    @get:Classpath
    abstract val classDirs: ConfigurableFileCollection

    /**
     * The source directories of the classes, for naming a source file by its full path and placing a
     * violation at the line of its import. The Java and Kotlin files in them are inputs through [sourceFiles].
     */
    @get:Internal
    abstract val sourceDirs: ConfigurableFileCollection

    /**
     * The Java and Kotlin files under [sourceDirs]. A violation stands at the line of its import, which
     * an edit of the imports alone can move without changing a class, so they are inputs too.
     */
    @get:InputFiles
    @get:IgnoreEmptyDirectories
    @get:PathSensitive(PathSensitivity.RELATIVE)
    val sourceFiles: FileTree
        get() = sourceDirs.asFileTree.matching(PatternSet().include("**/*.java", "**/*.kt"))

    @get:InputFiles
    @get:Classpath
    abstract val toolClasspath: ConfigurableFileCollection

    @get:Input
    abstract val reportOnly: Property<Boolean>

    /**
     * When true, the verbose lines are printed with the violations; otherwise they go to the info level.
     * The violations go to the error level when they fail the build, so the cause stands with the failure
     * whatever the log level, and to the lifecycle level otherwise. The warnings go to the warn level.
     */
    @get:Input
    abstract val verbose: Property<Boolean>

    @get:Input
    @get:Optional
    abstract val basePackage: Property<String>

    @get:Input
    abstract val slices: ListProperty<String>

    /** Where the packages of the slices lie, `{slice}.{pkg}` or `{pkg}.{slice}`; absent for the default. */
    @get:Input
    @get:Optional
    abstract val slicePattern: Property<String>

    @get:Input
    abstract val defaultRules: ListProperty<String>

    @get:Input
    abstract val baseRules: ListProperty<String>

    /** The module this project is, or absent for a project outside the modules. */
    @get:Input
    @get:Optional
    abstract val module: Property<String>

    /** The path this project's module rules file is expected at, to catch one without a module name. */
    @get:Input
    abstract val moduleRulesFileConfigured: Property<String>

    /** Every module of the build, this one included; their rules files are inputs through [ModuleSpec]. */
    @get:Nested
    abstract val modules: ListProperty<ModuleSpec>

    /**
     * True when this task is the only one of the build that checks classes against the rules files, so an
     * allow that none of its classes uses is unused everywhere and reported as a warning. In a build where
     * several projects check their own classes, only the allows that apply within this project's module are.
     */
    @get:Input
    abstract val allClasses: Property<Boolean>

    /** The root directory of the build, so rules files are named by their path in messages. */
    @get:Internal
    abstract val rootDir: DirectoryProperty

    @get:OutputFile
    abstract val reportFile: RegularFileProperty

    @get:LocalState
    abstract val scriptCacheDir: DirectoryProperty

    @TaskAction
    fun check() {
        val rules = rulesFile.orNull?.asFile
        val moduleSpecs = modules.get()
        val currentModule = module.orNull?.trim()?.takeIf { it.isNotEmpty() }
        if (rules == null && defaultRules.get().isEmpty() && baseRules.get().isEmpty() && moduleSpecs.isEmpty()) {
            throw GradleException(
                "byterails: the rules file ${File(rulesFileConfigured.get()).absoluteFile.normalize().path} does not exist and no baseRules or defaultRules are set; add the file or set byterails { baseRules } or byterails { defaultRules }",
            )
        }
        if (currentModule == null) {
            val candidate = File(moduleRulesFileConfigured.get())
            if (candidate.isFile && candidate.canonicalFile != File(rulesFileConfigured.get()).canonicalFile) {
                throw GradleException("byterails: ${candidate.absoluteFile.normalize().path} is a module rules file, but the project sets no module name; set byterails { module.set(\"...\") }")
            }
        }
        val dirs = classDirs.files.filter { it.isDirectory }
        val report = reportFile.get().asFile
        val cache = scriptCacheDir.get().asFile
        val base = basePackage.orNull
        val showDetail = verbose.get()
        // The lines are held until the run is over: only then is it known whether they explain a failure.
        val lines = mutableListOf<Pair<Boolean, String>>()
        fun print(failing: Boolean) {
            for ((detail, line) in lines) {
                when {
                    detail && !showDetail -> logger.info(line)
                    !detail && line.startsWith(WARNING) -> logger.warn(line)
                    failing -> logger.error(line)
                    else -> logger.lifecycle(line)
                }
            }
            lines.clear()
        }
        val violations = try {
            ToolRunner.run(
                toolClasspath.files, rules, dirs, report, cache, base, slices.get(), slicePattern.orNull, defaultRules.get(), baseRules.get(),
                rootDir.get().asFile, currentModule, moduleSpecs, showDetail, sourceDirs.files.toList(), allClasses.get(),
                { line -> lines += false to line },
                { line -> lines += true to line },
            )
        } catch (e: Exception) {
            print(failing = true)
            throw e
        }
        val failing = violations > 0 && !reportOnly.get()
        print(failing)
        if (failing) {
            val noun = if (violations == 1) "violation" else "violations"
            throw GradleException(
                "byterails: $violations $noun, listed above; every reference is in ${report.absoluteFile.normalize().path} and in the output of ${ToolRunner.VERBOSE_SWITCH}",
            )
        }
    }

    private companion object {
        /** How the core starts a warning, which goes to the warn level. */
        const val WARNING = "byterails: warning:"
    }
}
