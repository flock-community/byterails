package community.flock.byterails.gradle

import org.gradle.api.DefaultTask
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.TaskAction

/**
 * Writes the schema of `byterails.dsl`: its keywords and where each of them stands. The language server
 * of flock-community/dsl-lang looks for it in `build/dsl/byterails.json`, and checks and completes a
 * `byterails.dsl` in an editor with it, so the project needs no schema of its own.
 *
 * The plugin writes the same file when it is applied, so it is there once an IDE has imported the
 * build. This task brings it back after a `clean`.
 */
abstract class ByterailsSchemaTask : DefaultTask() {

    @get:Input
    abstract val schema: Property<String>

    @get:OutputFile
    abstract val schemaFile: RegularFileProperty

    @TaskAction
    fun write() {
        schemaFile.get().asFile.apply { parentFile.mkdirs() }.writeText(schema.get())
    }
}
