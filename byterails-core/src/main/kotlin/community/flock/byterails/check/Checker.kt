package community.flock.byterails.check

import community.flock.byterails.analysis.AnalyzedClass
import community.flock.byterails.model.ClassName
import community.flock.byterails.model.ConfigProblem
import community.flock.byterails.model.DeclarationRole
import community.flock.byterails.model.EffectiveRule
import community.flock.byterails.model.ExclusiveGroup
import community.flock.byterails.model.PackageDeclaration
import community.flock.byterails.model.Prefix
import community.flock.byterails.model.ResolvedRuleSet
import community.flock.byterails.model.Rule
import community.flock.byterails.model.RuleKind
import community.flock.byterails.model.RuleSet
import community.flock.byterails.model.Severity
import community.flock.byterails.model.SlicePattern
import community.flock.byterails.model.SourceLocation
import community.flock.byterails.rules.DefaultRuleSet
import community.flock.byterails.rules.PredefinedRuleSet

/**
 * Evaluates analysed classes against a rule set.
 *
 * For every reference from a class in package P to a type T the order is: T inside P's own
 * declaration, T exclusive to another package, a deny in P's effective rules, an allow in P's
 * effective rules, otherwise not allowed. Every place a class refers to T is one occurrence of the
 * same violation. [check] then places every violation in the source and folds them per import, see
 * [SourceLocator].
 */
class Checker(
    private val ruleSet: RuleSet,
    private val warnings: List<ConfigProblem> = emptyList(),
    /**
     * True when the classes handed to [check] are every class the rules are checked against, as in a
     * build with one project to check. Only then can an allow that no class used be called unused
     * wherever it applies; otherwise only the rules that apply within the module being checked are,
     * see [unusedAllows].
     */
    private val allClasses: Boolean = false,
) {

    private val resolved = ResolvedRuleSet(ruleSet)

    private val currentModule = ruleSet.modules.firstOrNull { it.name == ruleSet.module }

    /** The allows that permitted at least one reference, each with the declaration it was written in; null for the root block. */
    private val usedAllows = HashSet<Pair<Rule, String?>>()

    fun check(classes: Sequence<AnalyzedClass>): CheckResult {
        val found = mutableListOf<Violation>()
        val firstLines = HashMap<ClassName, Int>()
        var classCount = 0
        val packages = HashSet<String>()
        val covering = HashSet<PackageDeclaration>()
        for (cls in classes) {
            classCount++
            packages += cls.name.packageName
            resolved.declarationFor(cls.name)?.let { covering += it }
            cls.firstLine?.let { firstLines[cls.name] = it }
            found += checkClass(cls)
        }
        val violations = SourceLocator().locate(found, firstLines)
        val packageRules = violations.mapNotNull { violation -> resolved.declarationFor(violation.className)?.let { rulesKey(violation.className, it) to it } }
            .distinctBy { it.first }
            .sortedBy { it.first }
            .associate { (key, declaration) -> key to packageRules(declaration) }
        val missing = missingBaseRules(violations)
        val misspelled = misspelled(covering)
        val reported = if (missing == null) violations else violations.map { if (isStandardLibraryUse(it)) it.copy(unlisted = true) else it }
        val notFound = classNotFound(covering, misspelled.keys)
        val unused = if (classCount == 0) emptyList() else unusedAllows(misspelled.keys + notFound.keys)
        return CheckResult(
            reported.sortedWith(ORDER), classCount, packages.size,
            warnings + listOfNotNull(missing) + misspelled.values + notFound.values + unused,
            ruleSet.module, packageRules,
        )
    }

    /**
     * A warning for every allow the rules file wrote that permitted no reference of any class it applies
     * to: no class under the block it stands in, nor under a package that inherits it, uses what it
     * allows. byterails is a whitelist, so such an allow can be removed, and keeping it lets the code it
     * allows in unnoticed later. An allow that only shares its references with another, such as
     * `allow("java.util")` next to `allow("java")`, is used. The rules of a base or default rule set, the
     * allows a slice or module derives from `exported`, and the rules of a block an earlier warning
     * already says reaches no class, one of [reported], are left alone. A line of the slice template is
     * used when it is in any slice.
     *
     * An allow is judged only when every class it applies to was checked: with [allClasses], always;
     * otherwise when every package it applies to lies in the module being checked, since no other project
     * compiles classes there. The root block of a build whose projects each check their own classes
     * against it is not judged, because the classes that use it may be in another project.
     */
    private fun unusedAllows(reported: Set<PackageDeclaration>): List<ConfigProblem> {
        val module = currentModule
        if (!allClasses && module == null) return emptyList()
        // Every rule the rules file wrote, with the block it stands in and the declarations that inherit it.
        val reach = LinkedHashMap<Pair<Rule, Int>, Reach>()
        val index = java.util.IdentityHashMap<PackageDeclaration, Int>()
        resolved.declarations.forEachIndexed { i, declaration -> index[declaration] = i }
        ruleSet.rootRules.forEach { reach.getOrPut(it to -1) { Reach(it, null) } }
        for (declaration in resolved.declarations) {
            for (effective in resolved.effectiveRules(declaration)) {
                val origin = effective.origin
                reach.getOrPut(effective.rule to (origin?.let(index::getValue) ?: -1)) { Reach(effective.rule, origin) }.declarations += declaration
            }
        }
        fun judged(entry: Reach): Boolean =
            allClasses || module != null && entry.origin != null && (entry.declarations + entry.origin).all { module.prefix.covers(it.prefix) }
        // A warning names a block of the slice template once, for its first slice; the others were written on the same line.
        val reportedBlocks = reported.map { it.location ?: it.name }.toSet()
        return reach.values
            .filter { it.rule.kind == RuleKind.ALLOW && it.rule.group == null && it.origin?.let { block -> (block.location ?: block.name) in reportedBlocks } != true }
            .filter(::judged)
            // One line of the slice template stands for a rule in every slice; it is used when one of them is.
            .groupBy { UnusedKey(it.rule.written ?: it.rule.prefix, it.rule.location, if (it.rule.location == null) blockKey(it.origin) else null) }
            .values
            .filter { copies -> copies.none { (it.rule to it.origin?.name) in usedAllows } }
            .map { copies ->
                val (rule, origin) = copies.first()
                val written = rule.written ?: rule.prefix
                val what = when {
                    written.isRoot -> "anything outside its own package"
                    origin?.slice != null && rule.written != null -> "${written.name} of its slice"
                    origin?.slice != null -> written.name
                    else -> rule.prefix.name
                }
                ConfigProblem(
                    Severity.WARNING,
                    "${rule.writtenText} ${block(origin)} is never used: no class it applies to references $what, so it has no effect and can be removed",
                    rule.location,
                )
            }
            .sortedWith(compareBy({ it.location?.file ?: "" }, { it.location?.line ?: 0 }))
    }

    /** A rule as the rules file wrote it in [origin], the root block for null, and the declarations that inherit it. */
    private data class Reach(val rule: Rule, val origin: PackageDeclaration?) {
        val declarations: MutableList<PackageDeclaration> = mutableListOf()
    }

    /**
     * What makes the copies of one written allow one rule: a template line stands for one rule in every slice.
     * A rule written in compiled code has no location, so the block tells it apart: for a package of a slice,
     * the package of the template.
     */
    private data class UnusedKey(val written: Prefix, val location: SourceLocation?, val block: String?)

    private fun blockKey(origin: PackageDeclaration?): String? {
        val slice = origin?.slice ?: return origin?.name
        return "slice { }:${slice.template.name}"
    }

    /** The block a rule stands in, as the rules file writes it: `in pkg("domain")`, `in pkg("domain") of slice { }` or `in the root block`. */
    private fun block(origin: PackageDeclaration?): String {
        if (origin == null) return "in the root block"
        val template = origin.slice?.template
        return when {
            origin.role == DeclarationRole.PACKAGE && template != null && !template.isRoot -> "in pkg(\"${template.name}\") of slice { }"
            origin.role == DeclarationRole.PACKAGE -> "in ${writtenDeclaration(origin.name)}"
            origin.role == DeclarationRole.MODULE_ROOT -> "at the top of ${origin.text}"
            else -> "in ${origin.text}"
        }
    }

    /** What the verbose output lists the rules of [className] under: its package, or the declaration when that names the class. */
    private fun rulesKey(className: ClassName, declaration: PackageDeclaration): String =
        if (declaration.coversPackage(className.packageName)) className.packageName else declaration.name

    /**
     * The declarations the rules file wrote that hold no class, by where they were written: a line of the
     * slice template stands for one declaration in every slice and holds no class when none of them does.
     */
    private fun empty(covering: Set<PackageDeclaration>): List<PackageDeclaration> =
        resolved.declarations
            .filter { it.role == DeclarationRole.PACKAGE && it.group == null && it.mergedFrom.isEmpty() }
            .filter { it !in covering }

    /**
     * A warning for every declaration the rules file wrote whose last segment starts with a capital letter,
     * so that it names a class, and that covers no class. Its rules reach nothing, which is how a misspelled
     * or moved class looks. A package name that starts with a capital letter is reported too; that is rare
     * enough to be worth a look. A line of the slice template is reported only when no slice has the class, and a
     * declaration that [misspelled] reported already, one of [reported], is not reported again.
     */
    private fun classNotFound(covering: Set<PackageDeclaration>, reported: Set<PackageDeclaration>): Map<PackageDeclaration, ConfigProblem> {
        val empty = empty(covering).toSet()
        return resolved.declarations
            .filter { it.role == DeclarationRole.PACKAGE && it.group == null && it.mergedFrom.isEmpty() && it.hasPackage }
            .filter { it.prefix.segments.last().first().isUpperCase() }
            // In a build with modules only the classes of one module are checked, so a class of another module is never found.
            .filter { declaration -> ruleSet.modules.isEmpty() || ruleSet.modules.firstOrNull { it.prefix.covers(declaration.prefix) } == currentModule }
            .groupBy { it.location ?: it.name }
            .values
            .filter { declarations -> declarations.all { it in empty } && declarations.none { it in reported } }
            .associate { declarations ->
                val first = declarations.first()
                val simple = first.prefix.segments.last()
                first to ConfigProblem(
                    Severity.WARNING,
                    "${written(first, declarationRef(first))} names the class ${first.name}, which is not among the checked classes; " +
                        "a declaration of a class covers that class, its nested classes and the Kotlin file class ${simple}Kt, " +
                        "so correct the name, because the rules of this block do not reach any class",
                    first.location,
                )
            }
    }

    /**
     * A warning for every package the rules file declares that holds no class and whose name is one
     * edit away from another declared package. Declaring a package a second time adds rules to it, so
     * a misspelled name is no error: it declares a new, empty package and the rules never reach the one
     * that was meant. A line of the slice template is reported once, for the first slice.
     */
    private fun misspelled(covering: Set<PackageDeclaration>): Map<PackageDeclaration, ConfigProblem> {
        val seen = HashSet<Any>()
        return empty(covering)
            .mapNotNull { empty ->
                val meant = resolved.declarations.firstOrNull { it !== empty && it.hasPackage && oneEditApart(it.name, empty.name) } ?: return@mapNotNull null
                if (!seen.add(empty.location ?: empty.name)) return@mapNotNull null
                val other = declarationRef(meant)
                empty to ConfigProblem(
                    Severity.WARNING,
                    "${written(empty, declarationRef(empty))} declares ${empty.name}, which has no classes and is one edit away from ${other.description}; " +
                        "if that package was meant, correct the name, because the rules of this block do not reach it",
                    empty.location,
                )
            }
            .toMap()
    }

    /** True when one letter changed, added or removed, or two neighbouring letters swapped, turns [a] into [b]. */
    private fun oneEditApart(a: String, b: String): Boolean {
        if (a == b || kotlin.math.abs(a.length - b.length) > 1) return false
        val (short, long) = if (a.length <= b.length) a to b else b to a
        val common = short.commonPrefixWith(long).length
        if (short.length != long.length) return short.substring(common) == long.substring(common + 1)
        val swapped = common + 1 < short.length && short[common] == long[common + 1] && short[common + 1] == long[common] &&
            short.substring(common + 2) == long.substring(common + 2)
        return swapped || short.substring(common + 1) == long.substring(common + 1)
    }

    /** True for a reference to the Java or Kotlin standard library that no rule allows. */
    private fun isStandardLibraryUse(violation: Violation): Boolean =
        violation.kind == ViolationKind.NOT_ALLOWED && violation.target?.let { target -> STANDARD_LIBRARIES.any { it.covers(target) } } == true

    /**
     * The warning that stands in for the uses of the Java and Kotlin standard libraries that no rule
     * allows, when there are so many that the cause is the build and not the code: at least
     * [UNLISTED_THRESHOLD] of them, in at least half of the source files that have rules. Null when they
     * are few enough to be read, and are then listed like any other violation.
     */
    private fun missingBaseRules(violations: List<Violation>): ConfigProblem? {
        val uses = violations.filter(::isStandardLibraryUse)
        if (uses.size < UNLISTED_THRESHOLD) return null
        val files = uses.map(SourceLocator::fileOf).distinct().size
        val checked = violations.filter { it.kind != ViolationKind.UNDECLARED_PACKAGE && it.kind != ViolationKind.WRONG_MODULE }
            .map(SourceLocator::fileOf).distinct().size
        if (files * 2 < checked) return null
        val kotlin = uses.any { use -> KOTLIN.any { it.covers(use.target!!) } }
        val id = if (kotlin) "kotlin" else "java"
        val library = if (kotlin) "the Kotlin and Java standard libraries" else "the Java standard library"
        return ConfigProblem(
            Severity.WARNING,
            "${uses.size} violations in $files ${if (files == 1) "file" else "files"} are not listed: they use $library, which no rule allows. " +
                "Apply the $id base rules, baseRules \"$id\" in the build or $id() in the rules file, or allow the packages in the root block; " +
                "the JSON report and the verbose output list every one",
            null,
        )
    }

    /** What a package may and may not use, rule by rule with where each was written. */
    private fun packageRules(declaration: PackageDeclaration) =
        PackageRules(declarationRef(declaration), resolved.effectiveRules(declaration).map { ruleRef(it.rule, it.origin) })

    /**
     * The violations of one class, one per referenced type it may not use, with every place it refers to
     * the type; and the violation of the class as a whole, if any. They are not yet placed in the source.
     */
    fun checkClass(cls: AnalyzedClass): List<Violation> {
        wrongModule(cls)?.let { return listOf(it) }
        val declaration = resolved.declarationFor(cls.name)
            ?: return listOf(undeclared(cls))
        val owner = ownerOf(cls)
        val slice = sliceRootOf(declaration)?.name
        val violations = mutableListOf<Violation>()
        naming(cls, declaration, owner)?.let { violations += it }
        val rules = resolved.effectiveRules(declaration)
        val decisions = LinkedHashMap<ClassName, Decision?>()
        val occurrences = HashMap<ClassName, MutableList<Occurrence>>()
        for (reference in cls.references) {
            val target = reference.target
            val decision = if (target in decisions) decisions[target] else evaluate(declaration, rules, target).also { decisions[target] = it }
            if (decision == null) continue
            occurrences.getOrPut(target) { mutableListOf() } += Occurrence(reference.site, reference.line, MemberNames.member(cls, reference.site), cls.name, target)
        }
        for ((target, decision) in decisions) {
            if (decision != null) violations += violation(cls, owner, declaration, target, decision, occurrences.getValue(target))
        }
        return if (slice == null) violations else violations.map { it.copy(slice = slice) }
    }

    /** What the rules say about a reference to [target] from a class under [declaration]; null when it is fine. */
    private fun evaluate(declaration: PackageDeclaration, rules: List<EffectiveRule>, target: ClassName): Decision? {
        if (declaration.covers(target)) return null
        resolved.exclusiveGroups.firstOrNull { it.prefix.covers(target) && !resolved.isInside(declaration, it) }
            ?.let { return Decision.Exclusive(it) }
        rules.firstOrNull { it.rule.kind == RuleKind.DENY && it.rule.prefix.covers(target) }
            ?.let { return Decision.Denied(it) }
        val granting = rules.filter { it.rule.kind != RuleKind.DENY && it.rule.prefix.covers(target) }
        if (granting.isNotEmpty()) {
            granting.forEach { if (it.rule.kind == RuleKind.ALLOW) usedAllows += it.rule to it.origin?.name }
            return null
        }
        val granted = rules.filter { it.rule.kind != RuleKind.DENY }
        val sets = granted.mapNotNull { PredefinedRuleSet.of(it.rule) }.distinct()
        val allows = granted
            .map { effective -> PredefinedRuleSet.of(effective.rule)?.let { "[${it.id}]" } ?: effective.rule.prefix.name }
            .distinct()
            .sorted()
        return Decision.NotAllowed(allows, sets.associate { it.id to it.allowsLabel }, HINTS.firstOrNull { (prefix, _) -> prefix.covers(target) }?.second)
    }

    /** The class a lambda or anonymous class is reported under, or null for a class reported under its own name. */
    private fun ownerOf(cls: AnalyzedClass): ClassName? = MemberNames.owner(cls).takeIf { it != cls.name }

    private fun violation(
        cls: AnalyzedClass,
        owner: ClassName?,
        declaration: PackageDeclaration,
        target: ClassName,
        decision: Decision,
        occurrences: List<Occurrence>,
    ): Violation {
        val declared = declarationRef(declaration)
        return when (decision) {
            is Decision.Exclusive -> {
                val group = decision.group
                val texts = Messages.exclusive(
                    cls.name, target, group.ownerDescription, group.owners[0].name, declared,
                    "exclusive(\"${writtenPrefix(group.prefix)}\")", written(declaration, declared), container(declaration),
                )
                val claims = group.claims.map { ruleRef(it.rule, it.owners[0]) }
                Violation(
                    ViolationKind.EXCLUSIVE, cls.name, target, claims[0].copy(sharedWith = claims.drop(1)), occurrences, emptyList(), declared, null,
                    cls.sourceFile, texts.message, texts.headline, texts.fix, owner = owner, clause = texts.clause,
                )
            }
            is Decision.Denied -> {
                val rule = ruleRef(decision.rule.rule, decision.rule.origin)
                val texts = Messages.denied(cls.name, target, rule)
                Violation(
                    ViolationKind.DENIED, cls.name, target, rule, occurrences, emptyList(), declared, null,
                    cls.sourceFile, texts.message, texts.headline, texts.fix, owner = owner, clause = texts.clause,
                )
            }
            is Decision.NotAllowed -> {
                val texts = Messages.notAllowed(cls.name, target, declared, writtenAllow(target, declaration), written(declaration, declared), container(declaration))
                Violation(
                    ViolationKind.NOT_ALLOWED, cls.name, target, null, occurrences, decision.allows, declared, null,
                    cls.sourceFile, texts.message, texts.headline, texts.fix, decision.hint, decision.ruleSets, owner, texts.clause,
                )
            }
        }
    }

    private fun naming(cls: AnalyzedClass, declaration: PackageDeclaration, owner: ClassName?): Violation? {
        if (!isNamingCandidate(cls)) return null
        val (holder, naming) = resolved.namingFor(declaration) ?: return null
        if (naming.patterns.any { it.matches(cls.namingName) }) return null
        val texts = Messages.naming(cls.name, naming.patterns)
        return Violation(
            ViolationKind.NAMING, cls.name, null,
            RuleRef(naming.text, holder.name, naming.location, holder.text, ruleSetOf(holder)), emptyList(), emptyList(), null, null,
            cls.sourceFile, texts.message, texts.headline, texts.fix, owner = owner, clause = texts.clause,
        )
    }

    private fun isNamingCandidate(cls: AnalyzedClass): Boolean =
        !cls.name.isNested && !cls.isSynthetic && !cls.isGenerated &&
            cls.name.simpleName != "package-info" && cls.name.simpleName != "module-info"

    /**
     * A class is compiled in the wrong place when it lies outside the module being checked, or inside a
     * module while another module or no module is being checked. Its rules are the wrong ones too, so
     * nothing else is reported for it.
     */
    private fun wrongModule(cls: AnalyzedClass): Violation? {
        if (ruleSet.modules.isEmpty()) return null
        val ownerModule = ruleSet.modules.firstOrNull { it.prefix.covers(cls.name) }
        if (ownerModule == currentModule) return null
        val mismatch = ModuleMismatch(currentModule, ownerModule)
        val texts = Messages.wrongModule(cls.name, mismatch)
        return Violation(
            ViolationKind.WRONG_MODULE, cls.name, null, null, emptyList(), emptyList(), null, mismatch,
            cls.sourceFile, texts.message, texts.headline, texts.fix, owner = ownerOf(cls), clause = texts.clause,
        )
    }

    private fun undeclared(cls: AnalyzedClass): Violation {
        val nearest = resolved.declarations
            .filter { it.hasPackage && (cls.name.packageName.startsWith(it.name + ".") || it.prefix.coversPackage(cls.name.packageName)) }
            .maxByOrNull { it.prefix.depth }
            ?.let(::declarationRef)
        val texts = Messages.undeclared(cls.name, nearest, writtenDeclaration(cls.name.packageName))
        return Violation(
            ViolationKind.UNDECLARED_PACKAGE, cls.name, null, null, emptyList(), emptyList(), nearest, null,
            cls.sourceFile, texts.message, texts.headline, texts.fix, owner = ownerOf(cls), clause = texts.clause,
        )
    }

    /** [packageName] without the base package, or null when it does not lie beneath it. */
    private fun relativeToBase(packageName: String): String? {
        val base = ruleSet.basePackage?.name ?: return null
        return packageName.removePrefix("$base.").takeIf { it != packageName && it.isNotEmpty() }
    }

    /**
     * The package of [target] as an allow in the rules file names it. A rule is read relative to the
     * base package only when it then points into the declared packages, so only then is the short form right.
     */
    private fun writtenAllow(target: ClassName): String {
        val used = Messages.targetPackage(target)
        val short = relativeToBase(target.packageName) ?: return used
        val prefix = Prefix.parse(target.packageName)
        return if (ruleSet.packages.any { it.touches(prefix) }) short else used
    }

    /**
     * The package of [target] as an allow names it in the block the fix for [declaration] goes into. In
     * `slice { }` a package of the same slice is named as the template names it, so the allow means that
     * package in every slice. Any other package is named as at the top of the file, except with the slice
     * pattern `{pkg}.{slice}`, where it is written out in full: a name relative to the base package, such
     * as `domain.orders`, would be read relative to the slice there.
     */
    private fun writtenAllow(target: ClassName, declaration: PackageDeclaration): String {
        val slice = sliceOfTemplatePackage(declaration) ?: return writtenAllow(target)
        if (target.packageName.isEmpty()) return writtenAllow(target)
        val used = resolved.declarationFor(target.packageName)
        val template = used?.slice?.template
        if (used != null && template != null && sliceRootOf(used) === slice) {
            val inTemplate = Prefix.concat(template, Prefix.parse(target.packageName).drop(used.prefix.depth))
            if (!inTemplate.isRoot) return inTemplate.name
        }
        return if (declaration.slice?.pattern == SlicePattern.PKG_SLICE) Messages.targetPackage(target) else writtenAllow(target)
    }

    /** A rule prefix as the rules file writes it, by the rule of [writtenAllow]. */
    private fun writtenPrefix(prefix: Prefix): String {
        val short = relativeToBase(prefix.name) ?: return prefix.name
        return if (ruleSet.packages.any { it.touches(prefix) }) short else prefix.name
    }

    /** The root of the slice [declaration] lies in, when a rule set declared it as a package of the slice template. */
    private fun sliceOfTemplatePackage(declaration: PackageDeclaration): PackageDeclaration? =
        sliceRootOf(declaration)?.takeIf { it !== declaration && declaration.group != null && declaration.role == DeclarationRole.PACKAGE }

    /** The root of the slice [declaration] lies in, or null for a declaration outside the slices. */
    private fun sliceRootOf(declaration: PackageDeclaration): PackageDeclaration? =
        resolved.chain(declaration).lastOrNull { it.role == DeclarationRole.SLICE_ROOT }

    /** `slice { }` for a package of the slice template that a rule set declared: where the rules file declares it too. */
    private fun container(declaration: PackageDeclaration): String? = sliceOfTemplatePackage(declaration)?.let { "slice { }" }

    /** The declaration of [packageName] as the rules file would write it: every declaration is relative to the base package. */
    private fun writtenDeclaration(packageName: String): String = when {
        packageName.isNotEmpty() && packageName == ruleSet.basePackage?.name -> "basePackage { }"
        else -> "pkg(\"${relativeToBase(packageName) ?: packageName.ifEmpty { "(default)" }}\")"
    }

    /**
     * A declaration as the rules file writes it: a `pkg` relative to the base package, or as the template
     * names it for a package of the slice template that a rule set declared, which is the same for either
     * slice pattern; any other as a message names it.
     */
    private fun written(declaration: PackageDeclaration, ref: DeclarationRef): String {
        val template = sliceOfTemplatePackage(declaration)?.let { declaration.slice?.template }
        return when {
            template != null -> "pkg(\"${template.name}\")"
            declaration.role == DeclarationRole.PACKAGE -> writtenDeclaration(declaration.name)
            else -> ref.text
        }
    }

    private fun ruleRef(rule: Rule, origin: PackageDeclaration?) =
        RuleRef(rule.text, origin?.name, rule.location, origin?.text, PredefinedRuleSet.of(rule)?.id)

    private fun declarationRef(declaration: PackageDeclaration) =
        DeclarationRef(
            declaration.name, declaration.text, declaration.location, declaration.flat, declaration.isolated, ruleSetOf(declaration),
            declaration.written, declaration.alsoAt,
        )

    /** The id of the rule set a declaration came from, read off its group. */
    private fun ruleSetOf(declaration: PackageDeclaration): String? =
        declaration.group?.takeIf { it.startsWith(DefaultRuleSet.GROUP) }?.removePrefix(DefaultRuleSet.GROUP)?.substringBefore(':')

    private sealed interface Decision {
        class Exclusive(val group: ExclusiveGroup) : Decision
        class Denied(val rule: EffectiveRule) : Decision
        class NotAllowed(val allows: List<String>, val ruleSets: Map<String, String>, val hint: String?) : Decision
    }

    private companion object {
        /** Standard-library violations from this number on are replaced by one warning, when most classes have them. */
        const val UNLISTED_THRESHOLD = 20

        val KOTLIN: List<Prefix> = listOf(Prefix.parse("kotlin"), Prefix.parse("org.jetbrains.annotations"))

        /** What the `java` and `kotlin` base rule sets are for: packages every class of the language references. */
        val STANDARD_LIBRARIES: List<Prefix> = KOTLIN + Prefix.parse("java")

        /** References the compilers write into every class, which a first-time user has not thought about. */
        val HINTS: List<Pair<Prefix, String>> = listOf(
            Prefix.parse("org.jetbrains.annotations") to
                "the Kotlin compiler puts these nullability annotations on every declaration; allow(\"org.jetbrains.annotations\") in the root block",
            Prefix.parse("kotlin") to "the Kotlin compiler references its runtime from every class; allow(\"kotlin\") in the root block",
            Prefix.parse("java.lang") to "every class references java.lang; allow(\"java.lang\") in the root block",
        )

        /** By package, then in the order a reader meets them: source file by source file, line by line. */
        val ORDER: Comparator<Violation> = compareBy<Violation> { it.className.packageName }
            .thenBy { it.sourceFile ?: "" }
            .thenBy { it.source?.line ?: Int.MAX_VALUE }
            .thenBy { it.kind.ordinal }
            .thenBy { it.className.name }
            .thenBy { it.target?.name ?: "" }
    }
}

/** Helper for callers that want a violation's class name without the site. */
val Violation.packageName: String get() = className.packageName

/** Renders a class name for messages: the dotted name. */
fun ClassName.display(): String = name
