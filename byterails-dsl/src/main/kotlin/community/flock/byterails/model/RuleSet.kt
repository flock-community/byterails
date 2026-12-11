package community.flock.byterails.model

/** Where a declaration or rule was written, when it came from a script. */
data class SourceLocation(val file: String, val line: Int) {
    override fun toString(): String = "$file:$line"

    companion object {
        /** The line a declarative rules file is at, which has no script frame to find it by. */
        private val current = ThreadLocal<SourceLocation>()

        /**
         * The line being read of a declarative rules file, else the nearest script frame on the current
         * stack, or null when the DSL is used from compiled code.
         */
        fun capture(): SourceLocation? =
            current.get() ?: Thread.currentThread().stackTrace
                .firstOrNull { it.fileName?.endsWith(".kts") == true }
                ?.let { SourceLocation(it.fileName!!, it.lineNumber) }

        /** Runs [block] with [location] as what [capture] answers, for a rules file that is read rather than run. */
        internal fun <T> at(location: SourceLocation, block: () -> T): T {
            val previous = current.get()
            current.set(location)
            try {
                return block()
            } finally {
                if (previous == null) current.remove() else current.set(previous)
            }
        }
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
    /**
     * The prefix as the rules file wrote it, once a base package, a module or a slice has placed the rule
     * elsewhere; null while [prefix] is the prefix as written. The copies one template line makes, one per
     * slice, share it.
     */
    val written: Prefix? = null,
) {
    /** The rule as it was written, `deny("jakarta.persistence")`. */
    val text: String get() = "${kind.keyword}(\"${prefix.name}\")"

    /** The rule as the rules file wrote it, before a base package, module or slice placed it: `allow("domain")`, or `allowAnything()`. */
    val writtenText: String get() {
        val original = written ?: prefix
        return if (kind == RuleKind.ALLOW && original.isRoot) "allowAnything()" else "${kind.keyword}(\"${original.name}\")"
    }

    /** This rule with [placed] as its prefix, remembering the prefix as written. */
    fun placedAt(placed: Prefix): Rule = copy(prefix = placed, written = written ?: prefix)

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
 *
 * A package may be declared more than once, by a default rule set and by the rules file for example.
 * [merged] turns such declarations into one, which keeps the ones it was made of in [mergedFrom].
 *
 * A declaration a slice template expanded into knows its place in the slice, [slice]. Inheritance
 * follows the package tree, except in a slice placed as `{pkg}.{slice}`, whose packages lie under the
 * packages of the template and not under one another: there a package of the slice inherits from the
 * slice root and from the packages of the template that enclose its own, see [encloses].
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
    /** The declarations of this package that [merged] made into this one, in the order written; empty for a package declared once. */
    val mergedFrom: List<PackageDeclaration> = emptyList(),
    /** For a declaration a slice template expanded into: the slice and the package of the template it stands for. */
    val slice: SliceMember? = null,
) {
    val name: String get() = prefix.name

    /**
     * False for the root of a slice placed as `{pkg}.{slice}`. Such a slice lies in one package under each
     * package of its template and has no package of its own, so its root covers no class: it holds the rules every
     * package of the slice inherits. [prefix] is then the slice as the build names it, under the base package.
     */
    val hasPackage: Boolean get() = !(role == DeclarationRole.SLICE_ROOT && slice?.pattern == SlicePattern.PKG_SLICE)

    /** True when the rules file declares the package, alone or next to a rule set. */
    val written: Boolean get() = if (mergedFrom.isEmpty()) group == null else mergedFrom.any { it.group == null }

    /** Where else the package is declared, for one declared more than once: every place but [location]. */
    val alsoAt: List<SourceLocation> get() = mergedFrom.mapNotNull { it.location }.distinct().filter { it != location }

    /** The declaration as a message names it: `pkg("com.acme.domain")`, `basePackage { }`, `slice { }` or the module's rules file. */
    val text: String get() = when (role) {
        DeclarationRole.PACKAGE -> "pkg(\"$name\")"
        DeclarationRole.BASE_PACKAGE -> "basePackage { }"
        DeclarationRole.SLICE_ROOT -> "slice { }"
        DeclarationRole.MODULE_ROOT -> "the rules file of module \"${module ?: name}\""
    }

    /** True when [other] lies in the subtree this declaration covers; for a flat declaration, only the package itself. */
    fun covers(other: Prefix): Boolean = hasPackage && if (flat) other == prefix else prefix.covers(other)

    /**
     * True when the class [className] falls under this declaration. A declaration that names a class, such as
     * `pkg("com.acme.Application")`, covers that class, its nested classes and the class Kotlin compiles the
     * top-level functions of `Application.kt` into, `ApplicationKt`; see [ClassName.fileClassSegments].
     */
    fun covers(className: ClassName): Boolean = hasPackage && when {
        flat -> className.packageName == prefix.name
        else -> prefix.covers(className) || className.fileClassSegments?.let(prefix::covers) == true
    }

    fun coversPackage(packageName: String): Boolean = hasPackage && if (flat) packageName == prefix.name else prefix.coversPackage(packageName)

    /**
     * True when a rule prefixed to [candidate] would point into this declaration's tree, either way round. For
     * a flat declaration that includes a class directly in the package, a name beneath it whose last segment
     * starts with a capital letter, so that `allow("application.ApplicationConfiguration")` points into a flat `application`.
     */
    fun touches(candidate: Prefix): Boolean = hasPackage && (candidate.covers(prefix) || covers(candidate) || flat && isClassIn(candidate))

    private fun isClassIn(candidate: Prefix): Boolean =
        candidate.depth == prefix.depth + 1 && prefix.covers(candidate) && candidate.segments.last().first().isUpperCase()

    /**
     * True when [other] inherits the rules of this declaration, itself included. That is when [other] lies
     * in the subtree this declaration covers, and, in a slice placed as `{pkg}.{slice}`, when this is the
     * slice's root or a package of the template that encloses [other]'s package of the template, as it would
     * with `{slice}.{pkg}`: `adapters.inbound` encloses `adapters.inbound.controllers` of the same slice.
     */
    fun encloses(other: PackageDeclaration): Boolean {
        if (covers(other.prefix)) return true
        val mine = slice?.takeIf { it.pattern == SlicePattern.PKG_SLICE } ?: return false
        val theirs = other.slice?.takeIf { it.pattern == SlicePattern.PKG_SLICE } ?: return false
        if (mine.slice != theirs.slice || home != other.home) return false
        return if (flat) mine.template == theirs.template else mine.template.covers(theirs.template)
    }

    /**
     * For a declaration of a slice placed as `{pkg}.{slice}`: the package the packages of its template lie
     * in, the base package or the root of a module, which tells the same slice name in two modules apart.
     */
    private val home: Prefix? get() = slice?.let { prefix.dropLast(it.template.depth + it.slice.depth) }
}

/**
 * Where a declaration that a slice template expanded into stands: in [slice], as the build names it,
 * relative to the base package or module, for the package [template] of the template, the root prefix
 * for the slice root. [pattern] says where the slice lies: `orders.domain` or `domain.orders`.
 */
data class SliceMember(val slice: Prefix, val template: Prefix, val pattern: SlicePattern)

/** The construct a [PackageDeclaration] was written with. */
enum class DeclarationRole(internal val precedence: Int) {
    /** `pkg("a.b") { }`, in a rules file or a rule set. */
    PACKAGE(0),
    /** `basePackage { }`: the base package itself. */
    BASE_PACKAGE(1),
    /** The root of a slice, declared by the `slice { }` block. */
    SLICE_ROOT(2),
    /** The root of a module, declared implicitly by naming the module in the build. */
    MODULE_ROOT(3),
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

/**
 * The declarations with every package that is declared more than once made into one declaration, in
 * the order the packages were first declared.
 *
 * The one declaration has the rules of all of them, each rule with the group and location it came
 * with, so a rule of a rule set stays a rule of that set. It is isolated or flat when one of them is,
 * so a second declaration adds rules and cannot lift what the first one fixed. It carries the group of
 * the rule set that declared the package, when one did, and that declaration's location; otherwise the
 * location of the first. The naming block is the first one; a second is a problem the validator reports.
 * The root of a slice placed as `{pkg}.{slice}` has no package, so it is never one with a package of the same name.
 */
fun List<PackageDeclaration>.merged(): List<PackageDeclaration> =
    groupBy { it.prefix to it.hasPackage }.values.map { same ->
        if (same.size == 1) return@map same[0]
        val parts = same.flatMap { it.mergedFrom.ifEmpty { listOf(it) } }
        val primary = parts.firstOrNull { it.group != null } ?: parts[0]
        primary.copy(
            rules = parts.flatMap { it.rules },
            naming = parts.firstNotNullOfOrNull { it.naming },
            isolated = parts.any { it.isolated },
            flat = parts.any { it.flat },
            role = parts.map { it.role }.maxBy { it.precedence },
            module = parts.firstNotNullOfOrNull { it.module },
            mergedFrom = parts,
            slice = parts.firstNotNullOfOrNull { it.slice },
        )
    }
