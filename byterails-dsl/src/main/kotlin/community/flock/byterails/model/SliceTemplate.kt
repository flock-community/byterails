package community.flock.byterails.model

/**
 * Where the packages of a slice lie, a build setting next to the slices: `{slice}.{pkg}` puts the
 * packages of the `slice { }` block inside each slice, `{pkg}.{slice}` puts each slice inside the
 * packages of the block. The block reads the same in both: it describes one slice, its packages
 * relative to it.
 */
enum class SlicePattern(
    /** The text the build and the CLI use: `slicePattern.set("{pkg}.{slice}")`. */
    val text: String,
) {
    /**
     * `com.acme.orders.domain`: a slice is a package under the base package and the packages of the
     * template lie in it. The slice root covers the whole slice. The default.
     */
    SLICE_PKG("{slice}.{pkg}"),

    /**
     * `com.acme.domain.orders`: the packages of the template lie under the base package, and a slice is a
     * package in each of them, the name of the slice coming after the package of the template. The slice
     * has no package of its own; its root holds the rules every package of the slice inherits.
     */
    PKG_SLICE("{pkg}.{slice}"),
    ;

    companion object {
        /**
         * The pattern [text] stands for, [SLICE_PKG] for a blank or absent one. Spaces are ignored.
         *
         * @throws ConfigException for a text that is not a pattern, with the patterns that are.
         */
        fun parse(text: String?): SlicePattern {
            val written = text?.trim().orEmpty()
            if (written.isEmpty()) return SLICE_PKG
            entries.firstOrNull { it.text == written.filterNot(Char::isWhitespace) }?.let { return it }
            // "{layer}.{slice}" or "${slice}.${pkg}": the side that names the slice says which was meant.
            val sides = written.split('.').map { "slice" in it.lowercase() }
            val meant = when (sides) {
                listOf(false, true) -> PKG_SLICE
                listOf(true, false) -> SLICE_PKG
                else -> null
            }?.let { "; did you mean \"${it.text}\"?" } ?: ""
            throw ConfigException(
                "the slice pattern \"$written\" is not known; it is ${entries.joinToString(" or ") { "\"${it.text}\"" }}$meant",
                phase = ConfigPhase.SETTINGS,
            )
        }
    }
}

/**
 * The structure of one slice, as the rules file's `slice { }` block describes it.
 *
 * Which slices exist is a build setting: the plugin's `slices` list names sibling packages, relative
 * to the base package, and [withSlices] applies the template to each of them. Template rules are
 * written relative to a slice: a prefix that points into the template's packages is prefixed with
 * the slice, anything else is taken as written. Slices do not see each other, because nothing allows
 * them to, except the [exported] packages, which every slice may use in every other slice. An
 * exclusive in the template is owned by that package of every slice together.
 */
data class SliceTemplate(
    val exported: List<Prefix>,
    val rules: List<Rule>,
    val naming: NamingRules?,
    val packages: List<PackageDeclaration>,
    val location: SourceLocation?,
) {
    /** The ordinary declarations this template stands for, one set per slice, placed as [pattern] says. */
    fun expand(slices: List<Prefix>, pattern: SlicePattern = SlicePattern.SLICE_PKG): List<PackageDeclaration> {
        val id = location?.toString() ?: "slice"
        return slices.flatMap { slice ->
            val placement = Placement(slice, pattern)
            // A template exclusive is owned by every slice together, so one line gets one group; a rule
            // set's exclusive already carries such a group, and any other rule keeps the group it came with.
            // A line that stands for more than one package of the slice owns each of them by a group of its own.
            fun resolve(rule: Rule): List<Rule> {
                if (rule.prefix.isRoot) return listOf(rule)
                val group = if (rule.kind == RuleKind.EXCLUSIVE) rule.group ?: "$id:${rule.prefix.name}" else rule.group
                val targets = placement.resolve(rule.prefix)
                return when (targets.size) {
                    0 -> listOf(rule.copy(group = group))
                    1 -> listOf(rule.placedAt(targets[0].second).copy(group = group))
                    else -> targets.map { (key, placed) ->
                        rule.placedAt(placed).copy(group = if (rule.kind == RuleKind.EXCLUSIVE) "$group:${key.name}" else group)
                    }
                }
            }
            val exportedAllows = slices.filter { it != slice }.flatMap { other ->
                exported.flatMap { api ->
                    Placement(other, pattern).exported(api).map { placed ->
                        Rule(RuleKind.ALLOW, placed, location, "${Rule.EXPORTED_GROUP}$id:${api.name}")
                    }
                }
            }
            val sliceDeclaration = PackageDeclaration(
                placement.root, rules.flatMap(::resolve) + exportedAllows, naming, location,
                role = DeclarationRole.SLICE_ROOT, slice = SliceMember(slice, Prefix.ROOT, pattern),
            )
            val packageDeclarations = packages.map { template ->
                template.copy(
                    prefix = placement.place(template.prefix),
                    rules = template.rules.flatMap(::resolve),
                    slice = SliceMember(slice, template.prefix, pattern),
                )
            }
            listOf(sliceDeclaration) + packageDeclarations
        }
    }

    /** Where the packages of the template lie in one [slice]. */
    private inner class Placement(private val slice: Prefix, private val pattern: SlicePattern) {

        /** The slice root's prefix: the slice itself, which with `{pkg}.{slice}` no package has. */
        val root: Prefix get() = slice

        /**
         * The package of the template [template] in this slice, followed by [rest]: `orders.domain` with
         * `{slice}.{pkg}` and `domain.orders` with `{pkg}.{slice}`.
         */
        fun place(template: Prefix, rest: Prefix = Prefix.ROOT): Prefix = when (pattern) {
            SlicePattern.SLICE_PKG -> Prefix.concat(Prefix.concat(slice, template), rest)
            SlicePattern.PKG_SLICE -> Prefix.concat(Prefix.concat(template, slice), rest)
        }

        /**
         * What a rule prefix written relative to the slice points at in this slice, each with the name in
         * the template it stands for; empty when it points outside the template's packages and is taken as
         * written. The slice root would cover any candidate, so only the template packages decide.
         *
         * With `{slice}.{pkg}` that is one prefix under the slice. With `{pkg}.{slice}` the packages of the template no
         * longer lie beneath one another, so a prefix stands for the place of the deepest template package
         * that covers it, the rest of the name after the slice, and for the package of every template
         * package it covers: `adapters` in the slice `orders` is `adapters.inbound.orders` and
         * `adapters.outbound.orders`.
         */
        fun resolve(prefix: Prefix): List<Pair<Prefix, Prefix>> {
            if (packages.none { it.touches(prefix) }) return emptyList()
            if (pattern == SlicePattern.SLICE_PKG) return listOf(prefix to Prefix.concat(slice, prefix))
            val enclosing = packages.filter { it.covers(prefix) }.maxByOrNull { it.prefix.depth }
            val within = packages.filter { prefix.covers(it.prefix) && it.prefix != enclosing?.prefix }
            val own = enclosing?.let { prefix to place(it.prefix, prefix.drop(it.prefix.depth)) }
            return (listOfNotNull(own) + within.map { it.prefix to place(it.prefix) }).distinctBy { it.second }
        }

        /** What an `exported` package of the template is in this slice: always a place in the slice. */
        fun exported(api: Prefix): List<Prefix> =
            resolve(api).map { it.second }.ifEmpty { listOf(place(api)) }
    }
}

/**
 * Applies the rule set's slice template to the named [slices], which are package names relative to
 * the base package, placed as [pattern] says. Apply this before [withBasePackage].
 *
 * @throws ConfigException when slices are named but the rules file has no `slice { }` block, or the
 *   rules file has one and no slices are named; and, with `{pkg}.{slice}`, when the block declares
 *   no package or exports one it does not declare, since such a slice would have nowhere to be.
 */
fun RuleSet.withSlices(slices: List<String>?, pattern: SlicePattern = SlicePattern.SLICE_PKG): RuleSet {
    val names = slices.orEmpty().map { it.trim() }.filter { it.isNotEmpty() }
    val template = sliceTemplate
    if (template == null) {
        if (names.isEmpty()) return this
        throw ConfigException(
            "slices ${names.joinToString(", ")} are configured in the build, but the rules file has no slice { } block; add one or remove the slices",
            phase = ConfigPhase.SETTINGS,
        )
    }
    if (names.isEmpty()) {
        throw ConfigException("the slice { } block needs slices, but no slices are configured in the build", template.location, ConfigPhase.SETTINGS)
    }
    val prefixes = names.map { name ->
        try {
            Prefix.parse(name)
        } catch (e: IllegalArgumentException) {
            throw ConfigException("the slice name \"$name\" ${e.message}", phase = ConfigPhase.SETTINGS)
        }
    }
    if (pattern == SlicePattern.PKG_SLICE) slicesInPackagesProblems(template)?.let { throw ConfigException(it) }
    return copy(packages = packages + template.expand(prefixes, pattern), sliceTemplate = null)
}

/**
 * What keeps a template from being placed as `{pkg}.{slice}`: with that pattern a slice is only the
 * packages of its template, one under each of them, so a template must declare a package, and an
 * exported package must be one of them or lie in one.
 */
private fun slicesInPackagesProblems(template: SliceTemplate): List<ConfigProblem>? {
    val problems = mutableListOf<ConfigProblem>()
    if (template.packages.isEmpty()) {
        problems += ConfigProblem(
            Severity.ERROR,
            "the slice { } block declares no package, and with slicePattern \"{pkg}.{slice}\" a slice lies in the packages of its template; declare them with pkg(\"...\")",
            template.location,
        )
    }
    template.exported.filter { api -> template.packages.none { it.touches(api) } }.forEach { api ->
        problems += ConfigProblem(
            Severity.ERROR,
            "exported(\"${api.name}\") names no package of the slice { } block, and with slicePattern \"{pkg}.{slice}\" a slice has no package of its own to hold it; declare it with pkg(\"${api.name}\")",
            template.location,
        )
    }
    return problems.takeIf { it.isNotEmpty() }
}
