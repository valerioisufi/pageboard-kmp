/**
 * What breaks the modules already built on a public API, from the dumps of `api/` (GRASP Information
 * Expert): [before] and [after] are the same dump, of the JVM, of Android or of the klibs.
 *
 * A declaration that is gone or is written differently breaks them. Three additions do too: an
 * abstract member of a type that others may implement, an entry of an enum and a subtype of a sealed
 * type, which a `when` built before does not know. What the dumps do not show (the value of a
 * constant, the body of an inline function) is not seen.
 */
internal fun apiBreaks(before: String, after: String): List<String> {
    val old = declarations(before)
    val new = declarations(after)
    val removed = old - new
    val sealed = old.mapNotNull { SEALED.find(it.last())?.groupValues?.get(1) }.toSet()
    val added = (new - old).filter { path ->
        val line = path.last()
        val parent = path.dropLast(1)
        val known = parent.isNotEmpty() && parent in old
        when {
            known && ABSTRACT.containsMatchIn(line.substringBefore("//")) -> true
            known && line.startsWith("enum entry ") -> true
            known && "java/lang/Enum" in parent.last() && JVM_FIELD.containsMatchIn(line) -> true
            else -> TYPE.containsMatchIn(line) && supertypes(line).any { it in sealed }
        }
    }
    return removed.map { "gone: ${shown(it)}" } + added.map { "added: ${shown(it)}" }
}

/** Every line of a dump, with the ones it is inside (a member with its class). */
private fun declarations(dump: String): Set<List<String>> = buildSet {
    val inside = mutableListOf<Pair<Int, String>>()
    for (raw in dump.lineSequence()) {
        val line = raw.trim()
        if (line.isEmpty() || line == "}" || line.startsWith("//")) continue
        val indent = raw.length - raw.trimStart().length
        while (inside.isNotEmpty() && inside.last().first >= indent) inside.removeLast()
        inside += indent to line
        add(inside.map { it.second })
    }
}

/** The names of the supertypes a declaration of a klib names, without their type arguments. */
private fun supertypes(line: String): List<String> {
    val declared = line.substringBefore("//").substringBefore('{')
    return if (" : " !in declared) emptyList() else declared.substringAfter(" : ").split(',').map { it.trim().substringBefore('<') }
}

private fun shown(path: List<String>): String = path.joinToString(" > ") { it.substringBefore("//").removeSuffix("{").trim().removeSuffix("{").trim() }

private val ABSTRACT = Regex("""\babstract (fun|val|var)\b""")
private val JVM_FIELD = Regex("""^public static final field """)
private val TYPE = Regex("""\b(class|interface|object)\b""")

/** A sealed type of a klib, by the name of its signature (`package/Outer.Inner`). */
private val SEALED = Regex("""^sealed (?:class|interface) .*// ([^|]+)\|""")
