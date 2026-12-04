package community.flock.byterails.model

/**
 * A dot-separated name prefix that matches on segment boundaries only.
 *
 * `com.acme.domain` covers `com.acme.domain` and `com.acme.domain.model`, and does not cover
 * `com.acme.domainservice`. A prefix may name a package or a class: `java.lang.System` covers
 * the class `java.lang.System` and any of its nested classes, and nothing else.
 */
class Prefix private constructor(val segments: List<String>) : Comparable<Prefix> {

    val name: String get() = segments.joinToString(".")

    val depth: Int get() = segments.size

    /** True for [ROOT], the empty prefix that covers every name. */
    val isRoot: Boolean get() = segments.isEmpty()

    /** True when [other] equals this prefix or lies beneath it. */
    fun covers(other: Prefix): Boolean = covers(other.segments)

    fun covers(className: ClassName): Boolean = covers(className.segments)

    fun coversPackage(packageName: String): Boolean = covers(packageSegments(packageName))

    fun covers(segments: List<String>): Boolean {
        if (segments.size < this.segments.size) return false
        for (i in this.segments.indices) {
            if (this.segments[i] != segments[i]) return false
        }
        return true
    }

    /** This prefix without its first [count] segments: `domain.model.money` minus one is `model.money`. */
    fun drop(count: Int): Prefix = Prefix(segments.drop(count))

    /** This prefix without its last [count] segments: `com.acme.domain.orders` minus one is `com.acme.domain`. */
    fun dropLast(count: Int): Prefix = Prefix(segments.dropLast(count))

    override fun compareTo(other: Prefix): Int = name.compareTo(other.name)

    override fun equals(other: Any?): Boolean = other is Prefix && other.segments == segments

    override fun hashCode(): Int = segments.hashCode()

    override fun toString(): String = name

    companion object {
        /** The empty prefix: the root of every package tree. */
        val ROOT: Prefix = Prefix(emptyList())

        /**
         * Parses [text] into a prefix.
         *
         * @throws IllegalArgumentException whose message is the reason, written to follow the name it is
         *   about: `pkg("com.acme.") must not start or end with a dot`.
         */
        fun parse(text: String): Prefix {
            val trimmed = text.trim()
            require(trimmed.isNotEmpty()) { "is empty" }
            require(!trimmed.startsWith('.') && !trimmed.endsWith('.')) { "must not start or end with a dot" }
            val segments = trimmed.split('.').flatMap { segment ->
                require(segment.isNotEmpty()) { "contains an empty segment" }
                require(isIdentifier(segment)) { "has the segment \"$segment\", which is not a valid identifier" }
                segment.split('$')
            }
            return Prefix(segments)
        }

        /** [base] followed by [rest]: the prefix `com.acme` plus `domain` is `com.acme.domain`. */
        fun concat(base: Prefix, rest: Prefix): Prefix = Prefix(base.segments + rest.segments)

        internal fun packageSegments(packageName: String): List<String> =
            if (packageName.isEmpty()) emptyList() else packageName.split('.')

        private fun isIdentifier(segment: String): Boolean =
            Character.isJavaIdentifierStart(segment[0]) && segment.all { Character.isJavaIdentifierPart(it) }
    }
}
