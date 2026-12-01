package community.flock.byterails.model

/** Where a declaration or rule was written, when it came from a script. */
data class SourceLocation(val file: String, val line: Int) {
    override fun toString(): String = "$file:$line"

    companion object {
        /** The nearest script frame on the current stack, or null when the DSL is used from compiled code. */
        fun capture(): SourceLocation? =
            Thread.currentThread().stackTrace
                .firstOrNull { it.fileName?.endsWith(".kts") == true }
                ?.let { SourceLocation(it.fileName!!, it.lineNumber) }
    }
}

enum class RuleKind(val keyword: String) {
    ALLOW("allow"),
    DENY("deny"),
    EXCLUSIVE("exclusive"),
}

data class Rule(
    val kind: RuleKind,
    val prefix: Prefix,
    val location: SourceLocation?,
    /**
     * Rules that one template line expanded into share a group. Exclusives of one group are owned
     * together, so every slice's copy permits the others; groups starting with `exported:` are the
     * allows a slice template derives for exported packages and are left out of cycle detection.
     */
    val group: String? = null,
) {
    /** The rule as it was written, `deny("jakarta.persistence")`. */
    val text: String get() = "${kind.keyword}(\"${prefix.name}\")"

    val isExported: Boolean get() = group?.startsWith(EXPORTED_GROUP) == true

    /** True for a rule of a base rule set, which reaches every package, an isolated one included. */
    val isBase: Boolean get() = group?.startsWith(BASE_GROUP) == true

    companion object {
        const val EXPORTED_GROUP = "exported:"
        const val BASE_GROUP = "base:"
    }
}

sealed interface NamePattern {
    val text: String

    fun matches(simpleName: String): Boolean

    data class EndsWith(val suffix: String) : NamePattern {
        override val text: String get() = "endsWith(\"$suffix\")"
        override fun matches(simpleName: String): Boolean = simpleName.endsWith(suffix)
    }

    data class StartsWith(val prefix: String) : NamePattern {
        override val text: String get() = "startsWith(\"$prefix\")"
        override fun matches(simpleName: String): Boolean = simpleName.startsWith(prefix)
    }

    class Matches(val regex: Regex) : NamePattern {
        override val text: String get() = "matches(\"${regex.pattern}\")"
        override fun matches(simpleName: String): Boolean = regex.matches(simpleName)
        override fun equals(other: Any?): Boolean = other is Matches && other.regex.pattern == regex.pattern
        override fun hashCode(): Int = regex.pattern.hashCode()
        override fun toString(): String = text
    }
}

/** A naming block: a class passes when at least one pattern matches its simple name. */
data class NamingRules(val patterns: List<NamePattern>, val location: SourceLocation?) {
    val text: String get() = "naming { ${patterns.joinToString("; ") { it.text }} }"
}

/**
 * A declared package subtree with its own rules.
 *
 * An [isolated] declaration inherits nothing: not the root block, not its enclosing declarations.
 * Its classes may reference only what the declaration itself lists, its own subtree and what the
 * base rules grant, such as the standard library of `kotlin`, which is how a domain package is kept
 * free of every external dependency whatever the rest of the file allows.
 *
 * A [flat] declaration covers the package itself and nothing beneath it: a class in a sub-package
 * is undeclared unless another declaration covers it, and the flat declaration neither encloses
 * sub-package declarations nor passes its rules or naming down to them.
 */
data class PackageDeclaration(
    val prefix: Prefix,
    val rules: List<Rule>,
    val naming: NamingRules?,
    val location: SourceLocation?,
    val isolated: Boolean = false,
    val flat: Boolean = false,
    /** The group of the default rule set this declaration came from, `default:<id>`, or null for one the user wrote. */
    val group: String? = null,
    /** How the declaration was written, which is how a message names it. */
    val role: DeclarationRole = DeclarationRole.PACKAGE,
    /** For a module root: the name of the module, set by `withModules`. */
    val module: String? = null,
) {
    val name: String get() = prefix.name

    /** The declaration as a message names it: `pkg("com.acme.domain")`, `basePackage { }`, `slice { }` or the module's rules file. */
    val text: String get() = when (role) {
        DeclarationRole.PACKAGE -> "pkg(\"$name\")"
        DeclarationRole.BASE_PACKAGE -> "basePackage { }"
        DeclarationRole.SLICE_ROOT -> "slice { }"
        DeclarationRole.MODULE_ROOT -> "the rules file of module \"${module ?: name}\""
    }

    /** True when [other] lies in the subtree this declaration covers; for a flat declaration, only the package itself. */
    fun covers(other: Prefix): Boolean = if (flat) other == prefix else prefix.covers(other)

    fun covers(className: ClassName): Boolean = if (flat) className.packageName == prefix.name else prefix.covers(className)

    fun coversPackage(packageName: String): Boolean = if (flat) packageName == prefix.name else prefix.coversPackage(packageName)

    /** True when a rule prefixed to [candidate] would point into this declaration's tree, either way round. */
    fun touches(candidate: Prefix): Boolean = candidate.covers(prefix) || covers(candidate)
}

/** The construct a [PackageDeclaration] was written with. */
enum class DeclarationRole {
    /** `pkg("a.b") { }`, in a rules file or a rule set. */
    PACKAGE,
    /** `basePackage { }`: the base package itself. */
    BASE_PACKAGE,
    /** The root of a slice, declared by the `slice { }` block. */
    SLICE_ROOT,
    /** The root of a module, declared implicitly by naming the module in the build. */
    MODULE_ROOT,
}

/** A package a module makes available to every other module, `exported("api")` in its rules file. */
data class Export(val prefix: Prefix, val location: SourceLocation?) {
    val text: String get() = "exported(\"${prefix.name}\")"
}

/**
 * The whole configuration: root rules, inherited by everything, plus the declared packages.
 *
 * [sliceTemplate] is the structure of one slice as the rules file describes it. Which slices exist is
 * configured in the build, and [withSlices] turns the template into ordinary declarations; a rule set
 * that still carries a template cannot be checked.
 *
 * [exported] is what the rules file of a module makes available to the other modules; [withModules]
 * turns it into allows, and a root rules file may not export anything. [modules] are the modules of
 * the build once [withModules] has run, and [module] is the one whose classes are being checked.
 */
data class RuleSet(
    val rootRules: List<Rule>,
    val packages: List<PackageDeclaration>,
    val sliceTemplate: SliceTemplate? = null,
    val exported: List<Export> = emptyList(),
    val modules: List<ModuleRoot> = emptyList(),
    val module: String? = null,
    /** What the DSL found wrong while the rules were built, reported together with what the validator finds. */
    val problems: List<ConfigProblem> = emptyList(),
    /** The base package the names were written relative to, once [withBasePackage] has run; messages use it to suggest names as the file writes them. */
    val basePackage: Prefix? = null,
)

/**
 * This rule set plus [other], which is how a base or default rule set joins a rules file or a build.
 *
 * Root rules of [other] join the root block, minus the ones this set already has; a base rule takes
 * the place of the same rule written in the file, so that it keeps reaching isolated packages. Its declarations
 * go under the base package. The packages of its slice template go into this set's template when
 * [sliced], creating one when the rules file has none, and under the base package otherwise, so a
 * layout written per slice applies unchanged to a service with a single slice. Nothing else of the
 * other template is taken.
 */
fun RuleSet.including(other: RuleSet, sliced: Boolean): RuleSet {
    fun Rule.same(rule: Rule) = kind == rule.kind && prefix == rule.prefix
    val kept = rootRules.filterNot { own -> !own.isBase && other.rootRules.any { it.isBase && it.same(own) } }
    val roots = other.rootRules.filter { rule -> kept.none { it.same(rule) } }
    val slicePackages = other.sliceTemplate?.packages.orEmpty()
    return if (sliced) {
        val template = sliceTemplate ?: SliceTemplate(emptyList(), emptyList(), null, emptyList(), other.sliceTemplate?.location)
        copy(
            rootRules = kept + roots,
            packages = packages + other.packages,
            sliceTemplate = template.copy(packages = template.packages + slicePackages),
            problems = problems + other.problems,
        )
    } else {
        copy(rootRules = kept + roots, packages = packages + other.packages + slicePackages, problems = problems + other.problems)
    }
}
