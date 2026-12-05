package community.flock.byterails.check

import community.flock.byterails.model.ClassName
import community.flock.byterails.model.NamePattern

/**
 * The sentences of a violation, one function per kind: the headline every violation with the same
 * root cause shares, the message for one class, and the fix. The console, the JSON report and the
 * build tools all print these, so the wording lives in one place.
 */
internal object Messages {

    /** [clause] is the [headline] without its subject, the package. */
    class Texts(val headline: String, val message: String, val fix: String, val clause: String = headline)

    /** The package a target lives in, or the class itself for a class in the default package. */
    fun targetPackage(target: ClassName): String = target.packageName.ifEmpty { target.name }

    /**
     * Where a rule for a package goes. A package the rules file declares takes the rule in its block. A
     * package only a rule set declares is declared in the rules file as well, with the rule, and the two
     * declarations are one.
     *
     * @param rule the rule to add, as the rules file writes it: `allow("org.slf4j")`.
     * @param here the declaration, as the rules file writes it: relative to the slice inside `slice { }`.
     * @param container `slice { }` for a package of the slice template, or null for one at the top of the file.
     */
    fun add(rule: String, declaration: DeclarationRef?, here: String, container: String?): String = when {
        declaration != null && !declaration.written -> "add $here { $rule } to ${container ?: "the rules file"}"
        declaration?.ruleSet != null && container != null -> "add $rule to $here in $container"
        else -> "add $rule to $here"
    }

    /**
     * @param allow the used package as the rules file writes it: relative to the base package when it lies under it.
     * @param here the declaration to add the allow to, as the rules file writes it.
     * @param container `slice { }` when the declaration is a package of the slice template that a rule set declared.
     */
    fun notAllowed(
        cls: ClassName,
        target: ClassName,
        declaration: DeclarationRef,
        allow: String = targetPackage(target),
        here: String = declaration.text,
        container: String? = null,
    ): Texts {
        val used = targetPackage(target)
        val fix = add("allow(\"$allow\")", declaration, here, container)
        return Texts(
            "${packageOf(cls)} uses $used, which no rule allows",
            "$cls uses $target, which no rule allows",
            fix,
            "uses $used, which no rule allows",
        )
    }

    fun denied(cls: ClassName, target: ClassName, rule: RuleRef): Texts {
        val used = targetPackage(target)
        return Texts(
            "${packageOf(cls)} uses $used, which ${rule.text} forbids",
            "$cls uses $target, which ${rule.text} forbids",
            "lift the deny",
            "uses $used, which ${rule.text} forbids",
        )
    }

    /**
     * [here] and [container] are as in [notAllowed].
     *
     * @param claim the exclusive as the owners wrote it, `exclusive("org.jooq")`: a package that claims the
     *   same prefix owns it together with them.
     */
    fun exclusive(
        cls: ClassName,
        target: ClassName,
        owners: String,
        firstOwner: String,
        declaration: DeclarationRef?,
        claim: String,
        here: String = declaration?.text ?: "pkg(\"${packageOf(cls)}\")",
        container: String? = null,
    ): Texts {
        val used = targetPackage(target)
        return Texts(
            "${packageOf(cls)} uses $used, which only $owners may use",
            "$cls uses $target, which only $owners may use",
            "move the code to $firstOwner, or ${add(claim, declaration, here, container)} to own it too",
            "uses $used, which only $owners may use",
        )
    }

    fun naming(cls: ClassName, patterns: List<NamePattern>): Texts {
        val phrase = must(patterns)
        return Texts(
            "classes in ${packageOf(cls)} must $phrase",
            "$cls must $phrase",
            "rename the classes, or move them out of ${packageOf(cls)}",
            "classes must $phrase",
        )
    }

    /** `end with "UseCase" or "Query"`, `start with "Abstract"`, `match /.*Port/`, the kinds joined with `or`. */
    fun must(patterns: List<NamePattern>): String {
        val groups = LinkedHashMap<String, MutableList<String>>()
        for (pattern in patterns) {
            when (pattern) {
                is NamePattern.EndsWith -> groups.getOrPut("end with") { mutableListOf() } += "\"${pattern.suffix}\""
                is NamePattern.StartsWith -> groups.getOrPut("start with") { mutableListOf() } += "\"${pattern.prefix}\""
                is NamePattern.Matches -> groups.getOrPut("match") { mutableListOf() } += "/${pattern.regex.pattern}/"
            }
        }
        return groups.entries.joinToString(" or ") { (verb, values) -> "$verb ${values.joinToString(" or ")}" }
    }

    /** [declare] is the declaration to add, as the rules file writes it: `pkg("stray")` under a base package. */
    fun undeclared(cls: ClassName, nearest: DeclarationRef?, declare: String = "pkg(\"${packageOf(cls)}\")"): Texts {
        val pkg = packageOf(cls)
        val note = nearest?.let { near ->
            val at = near.location?.let { " at $it" } ?: ""
            if (near.flat) "; ${near.text}$at is flat and covers no sub-packages" else "; the nearest declared package is ${near.text}$at"
        } ?: ""
        val fix = if (cls.packageName.isEmpty()) {
            "move the classes into a declared package; the default package cannot be declared"
        } else {
            "declare it with $declare in the rules file, or move its classes into a declared package"
        }
        return Texts(
            "package $pkg is not declared$note",
            "$cls lies in package $pkg, which is not declared$note",
            fix,
        )
    }

    fun wrongModule(cls: ClassName, mismatch: ModuleMismatch): Texts {
        val current = mismatch.compiledIn
        val owner = mismatch.owner
        val clause = when {
            owner == null -> "is compiled in module \"${current!!.name}\" but lies outside its package ${current.prefix}"
            current == null -> "belongs to module \"${owner.name}\", which owns ${owner.prefix}, but is compiled outside the modules"
            else -> "belongs to module \"${owner.name}\", which owns ${owner.prefix}, but is compiled in module \"${current.name}\""
        }
        fun sentence(subject: String) = "$subject $clause"
        val fix = when {
            owner == null -> "move the classes under ${current!!.prefix}, or into the project of the module that owns them"
            current == null -> "move the classes into the project of module \"${owner.name}\", or out of ${owner.prefix}"
            else -> "move the classes into the project of module \"${owner.name}\", or under ${current.prefix}"
        }
        return Texts(sentence(packageOf(cls)), sentence(cls.name), fix, clause)
    }

    fun packageOf(cls: ClassName): String = cls.packageName.ifEmpty { "(default)" }
}
