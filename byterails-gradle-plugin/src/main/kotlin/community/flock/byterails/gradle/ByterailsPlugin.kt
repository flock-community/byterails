package community.flock.byterails.gradle

import org.gradle.api.GradleException
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.file.Directory
import org.gradle.api.file.RegularFile
import org.gradle.api.plugins.JavaBasePlugin
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.SourceSetContainer
import java.io.File
import java.util.Properties

class ByterailsPlugin : Plugin<Project> {

    override fun apply(project: Project) {
        val extension = project.extensions.create("byterails", ByterailsExtension::class.java)
        extension.rulesFile.convention(defaultRulesFile(project, project.rootProject.layout.projectDirectory))
        extension.moduleRulesFile.convention(defaultRulesFile(project, project.layout.projectDirectory))
        extension.reportOnly.convention(
            project.providers.gradleProperty("byterails.reportOnly").map { it.equals("true", ignoreCase = true) }.orElse(false),
        )
        extension.verbose.convention(
            project.providers.gradleProperty("byterails.verbose").map { it.equals("true", ignoreCase = true) }.orElse(false),
        )
        // The root project configures what is shared: a module project inherits its base package, and
        // the root project's slices, base rules and default rules stay with the root rules file.
        val rootExtension = if (project === project.rootProject) null else project.rootProject.extensions.findByType(ByterailsExtension::class.java)
        if (rootExtension != null) {
            extension.basePackage.convention(rootExtension.basePackage)
            extension.slicePattern.convention(rootExtension.slicePattern)
        }

        val tool = project.configurations.create(TOOL_CONFIGURATION) { configuration ->
            configuration.isCanBeConsumed = false
            configuration.isVisible = false
            configuration.description = "The byterails core and rule sets used by the byterailsCheck task"
            configuration.defaultDependencies { dependencies ->
                val version = pluginVersion()
                dependencies.add(project.dependencies.create("community.flock.byterails:byterails-core:$version"))
                dependencies.add(project.dependencies.create("community.flock.byterails:byterails-rules:$version"))
            }
        }
        extension.toolClasspath.from(tool)

        val check = project.tasks.register(CHECK_TASK, ByterailsCheckTask::class.java) { task ->
            task.group = "verification"
            task.description = "Checks the compiled main classes against the rules file, byterails.kts or byterails.dsl"
            // Absent file: only an error when no base or default rules stand in for it, which the runner reports.
            task.rulesFile.set(extension.rulesFile.filter { it.asFile.isFile })
            task.rulesFileConfigured.set(extension.rulesFile.map { it.asFile.path })
            task.reportOnly.set(extension.reportOnly)
            task.verbose.set(extension.verbose)
            task.basePackage.set(extension.basePackage)
            task.slices.set(project.provider { if (extension.module.isPresent) rootExtension?.slices?.get().orEmpty() else extension.slices.get() })
            task.slicePattern.set(project.provider { if (extension.module.isPresent) rootExtension?.slicePattern?.orNull else extension.slicePattern.orNull })
            task.defaultRules.set(project.provider { if (extension.module.isPresent) rootExtension?.defaultRules?.get().orEmpty() else extension.defaultRules.get() })
            task.baseRules.set(project.provider { if (extension.module.isPresent) rootExtension?.baseRules?.get().orEmpty() else extension.baseRules.get() })
            task.module.set(extension.module)
            task.moduleRulesFileConfigured.set(extension.moduleRulesFile.map { it.asFile.path })
            task.modules.set(project.provider { modules(project) })
            task.allClasses.set(project.provider { checkingProjects(project) <= 1 })
            task.rootDir.set(project.rootProject.layout.projectDirectory)
            task.toolClasspath.from(extension.toolClasspath)
            task.reportFile.set(project.layout.buildDirectory.file("reports/byterails/violations.json"))
            task.scriptCacheDir.set(project.layout.buildDirectory.dir("byterails/script-cache"))
        }

        // The schema of byterails.dsl, where the language server of dsl-lang looks for it: in this project, and
        // in the root project, where the rules file of the build is. Written now, so that it is there once an
        // IDE has imported the build, and by a task, so that it comes back after a clean.
        val schema = schema()
        val schemaPath = "$SCHEMA_DIRECTORY/$SCHEMA_FILE"
        setOf(project, project.rootProject).forEach { target ->
            try {
                target.layout.buildDirectory.file(schemaPath).get().asFile.apply { parentFile.mkdirs() }.writeText(schema)
            } catch (e: java.io.IOException) {
                project.logger.debug("byterails: the schema of $DECLARATIVE_FILE is not written", e)
            }
        }
        val writeSchema = project.tasks.register(SCHEMA_TASK, ByterailsSchemaTask::class.java) { task ->
            task.group = "verification"
            task.description = "Writes the schema of $DECLARATIVE_FILE, with which an editor checks and completes the file"
            task.schema.set(schema)
            task.schemaFile.set(project.layout.buildDirectory.file(schemaPath))
        }
        check.configure { it.dependsOn(writeSchema) }

        project.plugins.withType(JavaBasePlugin::class.java) {
            val sourceSets = project.extensions.getByType(SourceSetContainer::class.java)
            check.configure { task ->
                task.classDirs.from(sourceSets.named("main").map { it.output.classesDirs })
                task.sourceDirs.from(sourceSets.named("main").map { it.allSource.sourceDirectories })
            }
            project.tasks.named("check") { it.dependsOn(check) }
        }
    }

    companion object {
        const val CHECK_TASK = "byterailsCheck"

        /** The Kotlin script, in which a rules file can be programmed. */
        const val SCRIPT_FILE = "byterails.kts"

        /** The declarative file: the same language without the programming. */
        const val DECLARATIVE_FILE = "byterails.dsl"

        /**
         * The rules file a directory holds when the build names none: `byterails.dsl` when that is the
         * one there, otherwise `byterails.kts`, which may be absent. Both in one directory is an error,
         * as nothing says which of them holds the rules.
         */
        fun defaultRulesFile(project: Project, directory: Directory): Provider<RegularFile> =
            directory.file(
                project.provider {
                    val dir = directory.asFile
                    val script = File(dir, SCRIPT_FILE).isFile
                    val declarative = File(dir, DECLARATIVE_FILE).isFile
                    if (script && declarative) {
                        throw GradleException(
                            "byterails: ${dir.absoluteFile.normalize().path} holds both $SCRIPT_FILE and $DECLARATIVE_FILE; keep one of them, or name the rules file in byterails { rulesFile } or byterails { moduleRulesFile }",
                        )
                    }
                    if (declarative) DECLARATIVE_FILE else SCRIPT_FILE
                },
            )
        const val TOOL_CONFIGURATION = "byterails"

        const val SCHEMA_TASK = "byterailsSchema"

        /** The folder of the build directory that the language server reads the schemas of a project from. */
        const val SCHEMA_DIRECTORY = "dsl"

        /** The schema of `byterails.dsl`. */
        const val SCHEMA_FILE = "byterails.json"

        /**
         * The schema the plugin comes with: the keywords of `byterails.dsl`, and the rule sets of
         * `byterails-rules` of this version. The build of the plugin makes it from the reader of the file.
         */
        fun schema(): String =
            ByterailsPlugin::class.java.getResourceAsStream("/community/flock/byterails/gradle/$SCHEMA_FILE")?.use { it.readBytes().toString(Charsets.UTF_8) }
                ?: error("byterails plugin schema is missing from community/flock/byterails/gradle/$SCHEMA_FILE")

        /**
         * Every module of the build: each project that applies the plugin and names a module. Read when
         * the task's inputs are resolved, once every project is configured.
         */
        fun modules(project: Project): List<ModuleSpec> =
            project.rootProject.allprojects.mapNotNull { candidate ->
                val extension = candidate.extensions.findByType(ByterailsExtension::class.java) ?: return@mapNotNull null
                val name = extension.module.orNull?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                ModuleSpec(
                    name, extension.moduleRulesFile.orNull?.asFile?.takeIf { it.isFile }, extension.slices.get(), extension.defaultRules.get(),
                    extension.baseRules.get(), extension.slicePattern.orNull,
                )
            }

        /**
         * How many projects of the build check classes against the rules files: those that apply the plugin
         * and compile JVM code. Read when the task's inputs are resolved, once every project is configured.
         */
        fun checkingProjects(project: Project): Int =
            project.rootProject.allprojects.count { candidate ->
                candidate.extensions.findByType(ByterailsExtension::class.java) != null &&
                    candidate.extensions.findByType(SourceSetContainer::class.java) != null
            }

        fun pluginVersion(): String =
            ByterailsPlugin::class.java.getResourceAsStream("/META-INF/byterails.properties").use { stream ->
                Properties().apply { if (stream != null) load(stream) }.getProperty("version")
            } ?: error("byterails plugin version is missing from META-INF/byterails.properties")
    }
}
