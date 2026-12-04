package community.flock.byterails.check

import community.flock.byterails.analysis.SourceText
import community.flock.byterails.model.ClassName
import java.io.File

/**
 * Places the violations of a run in the source and folds the references per import.
 *
 * The classes compiled from one source file share its imports, so a reference is placed at the
 * import that brings its type in, and every class, lambda and member of the file that uses the type
 * is one violation with it. A type the code writes out in full is a violation on every line that does.
 * A type the source names neither way, because it is inferred, inherited, inlined from a function of
 * another package or emitted by the compiler, is one violation per file, at the first line that uses
 * it. A violation that reports a class as a whole is placed at the package statement, or at the
 * class declaration when the class is misnamed.
 *
 * Only a source file named by its full path can be read. Without one, from a run without source
 * directories, every reference is placed at the first line that uses its type, and a class at the
 * first line its class file records.
 */
internal class SourceLocator(private val read: (String) -> SourceText? = { SourceText.read(File(it)) }) {

    private val texts = HashMap<String, SourceText?>()

    /**
     * @param found the violations of every class, one per class and referenced type, as [Checker.checkClass] finds them.
     * @param firstLines the lowest line every class file records, by class.
     */
    fun locate(found: List<Violation>, firstLines: Map<ClassName, Int>): List<Violation> {
        val (wholeClasses, references) = found.partition { it.target == null }
        return wholeClasses.map { it.copy(source = wholeClass(it, firstLines)) } +
            references.groupBy(::fileOf).values.flatMap { fold(it, firstLines) }
    }

    /** The package statement, or the class declaration for a naming violation, with the other as the fallback. */
    private fun wholeClass(violation: Violation, firstLines: Map<ClassName, Int>): SourceRef {
        val text = text(violation.sourceFile)
        val reported = violation.reportedClass
        val packageRef = text?.packageLine?.let { SourceRef(it, SourceForm.PACKAGE, violation.className.packageName) }
        val classLine = text?.declarationLine(reported.outermostSimpleName) ?: firstLines[violation.className] ?: firstLines[reported]
        val classRef = SourceRef(classLine, SourceForm.CLASS, reported.name)
        return if (violation.kind == ViolationKind.NAMING) classRef.takeIf { it.line != null } ?: packageRef ?: classRef else packageRef ?: classRef
    }

    /** The violations of the classes of one source file, one per import, per line that writes a type in full, and per type the source does not name. */
    private fun fold(findings: List<Violation>, firstLines: Map<ClassName, Int>): List<Violation> {
        val text = text(findings[0].sourceFile)
        val placed = LinkedHashMap<Key, MutableList<Placed>>()
        fun place(finding: Violation, ref: SourceRef, named: Boolean) {
            placed.getOrPut(Key(decision(finding), ref)) { mutableListOf() } += Placed(finding, named)
        }
        val unnamed = mutableListOf<Violation>()
        for (finding in findings) {
            val refs = text?.let { refs(it, finding.target!!) }.orEmpty()
            if (refs.isEmpty()) unnamed += finding
            refs.forEach { (ref, named) -> place(finding, ref, named) }
        }
        for ((target, uses) in unnamed.groupBy { it.target!! }) {
            val line = uses.flatMap { it.occurrences }.mapNotNull { it.line }.minOrNull()
                ?: uses.firstNotNullOfOrNull { text?.declarationLine(it.reportedClass.outermostSimpleName) }
                ?: uses.firstNotNullOfOrNull { firstLines[it.className] ?: firstLines[it.reportedClass] }
                ?: text?.packageLine
            val form = if (text == null) SourceForm.CLASS_FILE else SourceForm.USE
            uses.forEach { place(it, SourceRef(line, form, target.name), named = true) }
        }
        return placed.map { (key, members) -> merge(key.ref, members) }
    }

    /**
     * Where the source names [target]: the imports that fit it best, and every line that writes it out
     * in full. A type no import names, in the package of a Kotlin top-level function or property the
     * file imports, is taken to come with that function: a file facade, or the body of an inline
     * function. Each place says whether it names [target] itself rather than a class it is nested in,
     * a member of it or its package.
     */
    private fun refs(text: SourceText, target: ClassName): List<Pair<SourceRef, Boolean>> {
        val canonical = target.name.replace('$', '.')
        val packageName = target.packageName
        val scored = text.imports.mapNotNull { import -> score(import, canonical, packageName)?.let { import to it } }
        val best = scored.maxOfOrNull { it.second }
        val imports = scored.filter { it.second == best }.map { it.first }
        val topLevel = if (packageName.isEmpty()) null else "$packageName.${target.outermostSimpleName}"
        val qualified = topLevel?.let { name -> text.qualifiedLines(name).map { SourceRef(it, SourceForm.QUALIFIED, name) to (name == canonical) } }.orEmpty()
        val members = if (imports.isEmpty() && qualified.isEmpty()) text.imports.filter { isTopLevelMember(it, packageName) } else emptyList()
        return (imports + members).map { SourceRef(it.line, SourceForm.IMPORT, it.statement) to (!it.wildcard && it.name == canonical) } + qualified
    }

    /**
     * How well [import] fits the type [canonical] of [packageName]: 3 when it names the type, 2 when it
     * names a class the type is nested in or a member of the type, 1 for a wildcard over its package or
     * over a class it is nested in; null when the import does not bring the type in.
     */
    private fun score(import: SourceText.Import, canonical: String, packageName: String): Int? {
        val name = import.name
        val enclosing = canonical.startsWith("$name.") && name.length > packageName.length
        return when {
            import.wildcard -> 1.takeIf { name == packageName || name == canonical || enclosing }
            name == canonical -> 3
            enclosing || name.startsWith("$canonical.") -> 2
            else -> null
        }
    }

    /** A Kotlin import of a top-level function or property of [packageName]: `import org.acme.util.timed`. */
    private fun isTopLevelMember(import: SourceText.Import, packageName: String): Boolean =
        !import.wildcard && !import.static && packageName.isNotEmpty() &&
            import.name.substringBeforeLast('.') == packageName && import.name.substringAfterLast('.').first().isLowerCase()

    /**
     * One violation for the findings placed at [ref]: the class and type are those of the finding that
     * names the type the source names, or else of the first by name; the occurrences are all of theirs.
     */
    private fun merge(ref: SourceRef, members: List<Placed>): Violation {
        val primary = members.minWith(
            compareBy<Placed> { !it.named }
                .thenBy { it.finding.target!!.name }
                .thenBy { it.finding.reportedClass.name }
                .thenBy { it.finding.owner != null }
                .thenBy { it.finding.className.name },
        ).finding
        val occurrences = members.map { it.finding }.distinct().sortedBy { it.className.name }.flatMap { it.occurrences }
        return primary.copy(occurrences = occurrences, source = ref)
    }

    /** What decided a finding: findings at the same place fold into one violation only when they agree on it. */
    private fun decision(v: Violation): List<Any?> = listOf(v.kind, v.rule, v.allows, v.declaration, v.hint, v.headline, v.fix)

    private fun text(sourceFile: String?): SourceText? {
        if (sourceFile == null) return null
        if (sourceFile !in texts) texts[sourceFile] = read(sourceFile)
        return texts[sourceFile]
    }

    private data class Key(val decision: List<Any?>, val ref: SourceRef)

    /** A finding at a place, and whether the place names the finding's own type. */
    private class Placed(val finding: Violation, val named: Boolean)

    companion object {
        /**
         * The source file a violation comes from, told apart by its package as well: without source
         * directories a file is named by its file name alone. A class without a source file is a file of its own.
         */
        fun fileOf(v: Violation): Any = v.sourceFile?.let { v.className.packageName to it } ?: v.reportedClass
    }
}
