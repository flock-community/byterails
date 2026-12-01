package community.flock.byterails.analysis

import java.io.File

/**
 * Finds the source file a class was compiled from. A class file names its source by file name alone;
 * a console only makes a location clickable when it is a full path, so the name is looked up under the
 * source directories of the build.
 */
class SourceFiles(sourceDirs: Iterable<File>) {

    private val roots = sourceDirs.map { it.absoluteFile.normalize() }.filter { it.isDirectory }.distinct()

    /** Every file under the source directories by name, for a Kotlin file whose directory does not follow its package. */
    private val byName: Map<String, List<File>> by lazy {
        roots.flatMap { root -> root.walkTopDown().filter { it.isFile }.toList() }.distinct().groupBy { it.name }
    }

    /**
     * The full path of the source file of [cls], or the bare name the class file carries when the file
     * is not found or several files fit equally well.
     */
    fun resolve(cls: AnalyzedClass): String? {
        val name = cls.sourceFile ?: return null
        if (roots.isEmpty()) return name
        val packagePath = cls.name.packageName.replace('.', '/')
        roots.firstNotNullOfOrNull { root -> File(File(root, packagePath), name).takeIf { it.isFile } }?.let { return it.path }
        // Kotlin allows a directory layout that leaves out the common root package: the file whose
        // directories match the most trailing package segments is the one.
        val candidates = byName[name].orEmpty()
        if (candidates.size <= 1) return candidates.firstOrNull()?.path ?: name
        val packages = cls.name.packageName.split('.').reversed()
        val scored = candidates.groupBy { file ->
            val directories = generateSequence(file.parentFile) { it.parentFile }.map { it.name }
            directories.zip(packages.asSequence()).takeWhile { (directory, segment) -> directory == segment }.count()
        }
        return scored.maxByOrNull { it.key }?.value?.singleOrNull()?.path ?: name
    }
}
