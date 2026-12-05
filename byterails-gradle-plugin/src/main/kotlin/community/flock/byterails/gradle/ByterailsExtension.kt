package community.flock.byterails.gradle

import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property

/** `byterails { }` in a build script. */
abstract class ByterailsExtension {

    /**
     * The rules file: a Kotlin script, or a declarative file when its name ends in `.dsl`. Defaults to
     * `byterails.kts` in the root project directory, or `byterails.dsl` when that is the one there. It may be absent
     * when [baseRules] or [defaultRules] is set; the check then runs on those rule sets alone.
     */
    abstract val rulesFile: RegularFileProperty

    /**
     * A package every declaration in the rules file is relative to, for example `com.acme`, so the
     * file can say `pkg("domain")` for `com.acme.domain`. A rule prefix is prefixed too when it points
     * into the declared package tree, so `allow("domain")` and `allow("kotlin")` both mean what they
     * say. Unset by default: every name in the file is then absolute.
     */
    abstract val basePackage: Property<String>

    /**
     * The slices of the application: package names relative to the base package, for example
     * `orders` and `customers`. The rules file's `slice { }` block is applied to each of them.
     * Empty by default; a rules file with a slice block then fails to load.
     */
    abstract val slices: ListProperty<String>

    /**
     * Where the packages of the [slices] lie. `{slice}.{pkg}`, the default: a slice is a package under the
     * base package and the packages of the `slice { }` block lie in it, `com.acme.orders.domain`.
     * `{pkg}.{slice}`: the packages of the block lie under the base package and every slice lies in each of
     * them, `com.acme.domain.orders`. The `slice { }` block reads the same in both. A subproject inherits
     * the root project's value when the root project applies the plugin, so a module's slices are placed
     * like the root's unless the module says otherwise.
     */
    abstract val slicePattern: Property<String>

    /**
     * Base rule sets, by id: what a language gives every class. `java` allows the Java standard
     * library, `kotlin` the Kotlin one and the Java one it compiles to. Base rules apply to every
     * package, one marked `isolated()` included. On the root project they reach the whole build; on a
     * project with a [module] they apply under the module.
     */
    abstract val baseRules: ListProperty<String>

    /**
     * Default rule sets, by id: templates for an architecture, applied on top of the rules file or
     * instead of it. `hexagonal`: a `domain` package, in every slice or under the base package, that cannot have any
     * external dependency. `hexagonalSpring`: the hexagonal layout of a sliced Spring Boot service, with
     * the application class and `config` under the base package. On a project with a [module], the sets
     * apply under the module.
     */
    abstract val defaultRules: ListProperty<String>

    /**
     * The module this project is: a package relative to the base package, for example `orders`, that
     * this project's classes must live in and no other project may put classes in. The module's own
     * rules file, see [moduleRulesFile], declares what lies under it, and every project's check
     * loads the rules files of all modules. On a module project, [slices], [baseRules] and [defaultRules] belong to
     * the module. Unset by default: the project is then checked against the root rules file alone.
     */
    abstract val module: Property<String>

    /**
     * The rules file of this [module], relative to the module. Defaults to `byterails.kts` or
     * `byterails.dsl` in the project directory and may be absent, in which case the module has the root rules and its
     * base and default rules only. Ignored when [module] is unset.
     */
    abstract val moduleRulesFile: RegularFileProperty

    /**
     * When true, violations are printed and the build stays green. Defaults to the Gradle
     * property `byterails.reportOnly`, so `-Pbyterails.reportOnly=true` works without editing the build.
     */
    abstract val reportOnly: Property<Boolean>

    /**
     * When true, the check also prints every reference on a line of its own, with the fully qualified
     * names and the JVM descriptor as they stand in the class file, the settings of the run and the rules
     * in effect for every package with a violation. Defaults to the Gradle property `byterails.verbose`,
     * so `-Pbyterails.verbose=true` works without editing the build. The same lines are logged at the
     * info level on every run, so `--info` shows them too.
     */
    abstract val verbose: Property<Boolean>

    /**
     * The byterails core and its dependencies, loaded in a class loader of their own so that neither
     * Gradle's nor the build's Kotlin version interferes. Defaults to the `byterails` configuration,
     * which resolves the core matching this plugin's version.
     */
    abstract val toolClasspath: ConfigurableFileCollection
}
