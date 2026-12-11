package community.flock.byterails.model

/**
 * A JVM class name in both spellings, with the segments that prefix matching works on.
 *
 * For `com/acme/Foo$Bar` the segments are `com, acme, Foo, Bar`, so the prefix `com.acme.Foo`
 * covers the nested class and `com.acme` covers both.
 */
class ClassName(val internalName: String) {

    /** Dotted name, `com.acme.Foo$Bar`. */
    val name: String = internalName.replace('/', '.')

    /** `com.acme`, or an empty string for the default package. */
    val packageName: String = name.substringBeforeLast('.', "")

    /** `Foo$Bar`: the name after the last dot, nested classes included. */
    val simpleName: String = name.substringAfterLast('.')

    /** `Foo`: the top-level class this class lives in. */
    val outermostSimpleName: String = simpleName.substringBefore('$')

    val isNested: Boolean = simpleName.contains('$')

    val segments: List<String> = Prefix.packageSegments(packageName) + simpleName.split('$')

    /**
     * For the class Kotlin compiles the top-level functions and properties of a file into, `com/acme/OrdersKt`,
     * the segments of the class the file is named after, `com, acme, Orders`; for its nested and lambda classes
     * those segments followed by theirs. Null for any other class. By name only: a file renamed with
     * `@file:JvmName` is not recognised.
     */
    val fileClassSegments: List<String>? =
        if (outermostSimpleName.length > 2 && outermostSimpleName.endsWith("Kt")) {
            Prefix.packageSegments(packageName) + outermostSimpleName.removeSuffix("Kt") + simpleName.split('$').drop(1)
        } else {
            null
        }

    override fun equals(other: Any?): Boolean = other is ClassName && other.name == name

    override fun hashCode(): Int = name.hashCode()

    override fun toString(): String = name

    companion object {
        fun fromDotted(dotted: String): ClassName = ClassName(dotted.replace('.', '/'))
    }
}
