package community.flock.byterails.report

import community.flock.byterails.analysis.Site
import community.flock.byterails.check.CheckResult
import community.flock.byterails.check.Occurrence
import community.flock.byterails.check.SourceForm
import community.flock.byterails.check.Violation
import community.flock.byterails.check.ViolationKind

/**
 * Renders a [CheckResult] for whoever debugs the rules: every violation on one line, uncapped, with
 * its source file and line and the import or the name written out in full that stands there, and
 * under it every reference behind it, with the fully qualified names and the JVM descriptor as they
 * stand in the class file; then the effective rules of every package that has a violation. The build
 * tools show these lines with their own verbose switch or with byterails' `verbose` setting.
 */
object VerboseReporter {

    fun render(result: CheckResult): List<String> {
        val lines = mutableListOf<String>()
        result.violations.forEach { lines += render(it) }
        for ((packageName, rules) in result.packageRules) {
            lines += "byterails: rules of ${packageName.ifEmpty { "(default)" }}: ${rules.declaration.description}"
            if (rules.rules.isEmpty()) lines += "byterails:   (none)"
            rules.rules.forEach { lines += "byterails:   ${it.text} ${it.where}" }
        }
        return lines
    }

    /**
     * The violation on one line, at its source file and line; under it, for a reference violation, one
     * line per occurrence, at the line of the class file when it records one.
     */
    fun render(violation: Violation): List<String> {
        val head = "byterails: ${violation.kind.label.padEnd(12)} ${violation.location}"
        if (violation.target == null) {
            val rule = violation.rule?.let { "; ${it.text} ${it.where}" } ?: ""
            return listOf("$head  ${violation.message}$rule")
        }
        val uses = violation.occurrences.map { occurrence ->
            val generated = if (occurrence.member == null) " (generated)" else ""
            val at = (violation.sourceFile ?: "(no source file)") + (occurrence.line?.let { ":$it" } ?: "")
            "byterails: ${"".padEnd(12)} $at  ${site(occurrence)} uses ${occurrence.target}$generated"
        }
        return listOf("$head  ${what(violation)}; ${reason(violation)}") + uses
    }

    /** What stands at the line of the violation: the import, the name written out in full, or the class and the type it uses. */
    private fun what(violation: Violation): String = when (violation.source?.form) {
        SourceForm.IMPORT -> violation.source.text
        SourceForm.QUALIFIED -> "${violation.source.text} written out in full"
        SourceForm.USE -> "${violation.reportedClass} uses ${violation.target} without an import"
        else -> "${violation.reportedClass} uses ${violation.target}"
    }

    /** The class and member as the class file spells them: `com.acme.Order.place(Lcom/acme/Item;)V`. */
    private fun site(occurrence: Occurrence): String = when (val site = occurrence.site) {
        Site.ClassHeader -> "${occurrence.className} (class declaration)"
        is Site.Field -> "${occurrence.className}.${site.name}"
        is Site.Method -> "${occurrence.className}.${site.name}${site.descriptor}"
    }

    private fun reason(violation: Violation): String = when (violation.kind) {
        ViolationKind.NOT_ALLOWED -> {
            val may = if (violation.allows.isEmpty()) "nothing" else violation.allows.joinToString(", ")
            "no rule allows it; ${violation.declaration?.description ?: "the package"} may use $may"
        }
        else -> violation.rule?.let { "${it.text} ${it.where}" } ?: violation.message
    }
}
