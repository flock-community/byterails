package community.flock.byterails.model

/** A rule together with the declaration it came from; a null origin means the root block. */
data class EffectiveRule(val rule: Rule, val origin: PackageDeclaration?) {
    val originName: String get() = origin?.name ?: "root"
}

/** One `exclusive` line as written, and the declarations that hold it: one, or the same package of every slice for a template line. */
data class ExclusiveClaim(val rule: Rule, val owners: List<PackageDeclaration>)

/**
 * A prefix that is owned exclusively, and everything that owns it. Packages that claim the same prefix
 * own it together: each of them may use it and no other package may. [claims] holds one entry per
 * `exclusive` line, in the order written.
 */
data class ExclusiveGroup(val claims: List<ExclusiveClaim>) {
    /** The first claim, which is the one a message quotes. */
    val rule: Rule get() = claims[0].rule

    val owners: List<PackageDeclaration> get() = claims.flatMap { it.owners }.distinct()

    val prefix: Prefix get() = rule.prefix

    /** `com.acme.orders.infra and 2 more slices`, `com.acme.a and com.acme.b`, or the one owner. */
    val ownerDescription: String get() = describeOwners { it.name }

    /**
     * The owners in a sentence, each named by [name]. A template line names its first package and counts
     * the other slices; the claims are joined with `and`, after a comma when one of them already has one.
     */
    fun describeOwners(name: (PackageDeclaration) -> String): String {
        val parts = claims.map { claim ->
            when (claim.owners.size) {
                1 -> name(claim.owners[0])
                2 -> "${name(claim.owners[0])} and 1 more slice"
                else -> "${name(claim.owners[0])} and ${claim.owners.size - 1} more slices"
            }
        }.distinct()
        return when {
            parts.size == 1 -> parts[0]
            parts.any { " and " in it } -> parts.dropLast(1).joinToString(", ") + ", and " + parts.last()
            else -> parts.dropLast(1).joinToString(", ") + " and " + parts.last()
        }
    }
}

/**
 * A [RuleSet] with inheritance resolved: which declaration owns a package, which rules apply to it,
 * and which exclusives exist anywhere.
 */
class ResolvedRuleSet(val ruleSet: RuleSet) {

    /** The declared packages, one declaration each: a package declared more than once has the rules of all of them. */
    val declarations: List<PackageDeclaration> = ruleSet.packages.merged().sortedBy { it.prefix.depth }

    /** Every exclusive rule in the configuration with the declaration that owns it. */
    val exclusives: List<EffectiveRule> = declarations.flatMap { declaration ->
        declaration.rules.filter { it.kind == RuleKind.EXCLUSIVE }.map { EffectiveRule(it, declaration) }
    }

    /**
     * Exclusives grouped by ownership. A template line owns its prefix in every slice at once, and
     * packages that claim the same prefix, wherever the claims were written, own it together.
     */
    val exclusiveGroups: List<ExclusiveGroup> = exclusives
        .withIndex()
        .groupBy { (index, exclusive) -> exclusive.rule.group ?: "#$index" }
        .values
        .map { members -> ExclusiveClaim(members.first().value.rule, members.map { it.value.origin!! }) }
        .groupBy { it.rule.prefix }
        .values
        // A template line, which stands in every slice, comes before a single package: it is the one a message names first.
        .map { claims -> ExclusiveGroup(claims.sortedByDescending { it.owners.size }) }

    private val effectiveRulesByDeclaration = HashMap<PackageDeclaration, List<EffectiveRule>>()

    /** The most specific declaration covering [packageName], or null when the package is undeclared. */
    fun declarationFor(packageName: String): PackageDeclaration? =
        declarations.filter { it.coversPackage(packageName) }.maxByOrNull { it.prefix.depth }

    /**
     * The most specific declaration covering the class [className], or null when it is undeclared. That is
     * the declaration of its package, unless a declaration names the class itself, `pkg("com.acme.Application")`,
     * which then wins for that class; see [PackageDeclaration.covers].
     */
    fun declarationFor(className: ClassName): PackageDeclaration? =
        declarations.filter { it.covers(className) }.maxByOrNull { it.prefix.depth }

    /**
     * The declaration itself and every declaration enclosing it, outermost first: those whose subtree it
     * lies in, and in a slice placed as `{pkg}.{slice}` the slice root and the packages of the template that enclose
     * its own; see [PackageDeclaration.encloses].
     */
    fun chain(declaration: PackageDeclaration): List<PackageDeclaration> =
        declarations.filter { it.encloses(declaration) }

    /** The nearest declaration, self included, that carries a naming block. */
    fun namingFor(declaration: PackageDeclaration): Pair<PackageDeclaration, NamingRules>? =
        chain(declaration).lastOrNull { it.naming != null }?.let { it to it.naming!! }

    /**
     * Root rules first, then the rules of each enclosing declaration from the outermost in.
     * An isolated declaration gets the base rules and its own rules only.
     */
    fun effectiveRules(declaration: PackageDeclaration): List<EffectiveRule> =
        effectiveRulesByDeclaration.getOrPut(declaration) {
            if (declaration.isolated) {
                baseRules(declaration) + declaration.rules.map { EffectiveRule(it, declaration) }
            } else {
                ruleSet.rootRules.map { EffectiveRule(it, null) } +
                    chain(declaration).flatMap { enclosing -> enclosing.rules.map { EffectiveRule(it, enclosing) } }
            }
        }

    /**
     * The rules of the base rule sets, which reach every package, an isolated one included: those in
     * the root block, and those in the root of the module [declaration] belongs to, where the base
     * rules configured on a module live.
     */
    fun baseRules(declaration: PackageDeclaration): List<EffectiveRule> =
        ruleSet.rootRules.filter { it.isBase }.map { EffectiveRule(it, null) } +
            chain(declaration)
                .filter { it !== declaration && it.role == DeclarationRole.MODULE_ROOT }
                .flatMap { root -> root.rules.filter { it.isBase }.map { EffectiveRule(it, root) } }

    /** True when [declaration] lies inside a subtree owned by [group]. */
    fun isInside(declaration: PackageDeclaration?, group: ExclusiveGroup): Boolean =
        group.owners.any { isInside(declaration, it) }

    /**
     * True when [declaration] lies inside the subtree owned by [owner], the owner itself included; in a
     * slice placed as `{pkg}.{slice}`, when it inherits from [owner].
     */
    fun isInside(declaration: PackageDeclaration?, owner: PackageDeclaration): Boolean =
        declaration != null && owner.encloses(declaration)
}
