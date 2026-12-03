/** Where something that breaks is used, as compiled code names it. */
sealed interface BrokenPart {
    /** The class [name] (`a/b/Outer$Inner`), wherever it is named. */
    data class Type(val name: String) : BrokenPart

    /** The members of [owner], or of what extends it, with one of these [names]. */
    data class Member(val owner: String, val names: Set<String>) : BrokenPart

    /** The declarations of the package [pkg] (`a/b`) outside any class, with one of these [names]. */
    data class TopLevel(val pkg: String, val names: Set<String>) : BrokenPart

    /** The classes that extend or implement [type]. */
    data class Implementations(val type: String) : BrokenPart

    /** Every `when` that knows all the cases of [type]. */
    data class Branches(val type: String) : BrokenPart

    /** Not known: every module that uses the one that breaks. */
    data object Unknown : BrokenPart
}

/** What breaks in a public API: [text] for a person, [part] for who uses it. */
data class ApiBreak(val text: String, val part: BrokenPart)

/**
 * What breaks the modules already built on a public API, from the dumps of `api/` (GRASP Information
 * Expert): [before] and [after] are the same dump, of the JVM, of Android or of the klibs.
 *
 * A declaration that is gone or is written differently breaks them. Three additions do too: an
 * abstract member of a type that others may implement, an entry of an enum and a subtype of a sealed
 * type, which a `when` built before does not know. What the dumps do not show (the value of a
 * constant, the body of an inline function) is not seen.
 */
internal fun apiBreaks(before: String, after: String): List<ApiBreak> {
    val old = declarations(before)
    val new = declarations(after)
    val sealed = old.mapNotNull { SEALED.find(it.last())?.groupValues?.get(1) }.toSet()
    val removed = (old - new).map { ApiBreak("gone: ${shown(it)}", partOf(it)) }
    val added = (new - old).mapNotNull { path ->
        val line = path.last()
        val parent = path.dropLast(1)
        val known = parent.isNotEmpty() && parent in old
        val part = when {
            known && ABSTRACT.containsMatchIn(line.substringBefore("//")) -> typeOf(parent.last())?.let { BrokenPart.Implementations(it) }
            known && (line.startsWith("enum entry ") || "java/lang/Enum" in parent.last() && JVM_FIELD.containsMatchIn(line)) ->
                typeOf(parent.last())?.let { BrokenPart.Branches(it) }
            TYPE.containsMatchIn(line.substringBefore("//")) && supertypes(line).any { it in sealed } ->
                BrokenPart.Branches(jvmName(supertypes(line).first { it in sealed }))
            else -> return@mapNotNull null
        }
        ApiBreak("added: ${shown(path)}", part ?: BrokenPart.Unknown)
    }
    return removed + added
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

/** Who uses the declaration at the end of [path], a type, a member of one or neither. */
private fun partOf(path: List<String>): BrokenPart {
    val line = path.last()
    if (isType(line)) return typeOf(line)?.let { BrokenPart.Type(it) } ?: BrokenPart.Unknown
    val names = namesOf(line) ?: return BrokenPart.Unknown
    val owner = path.dropLast(1).lastOrNull { isType(it) }
    if (owner != null) return typeOf(owner)?.let { BrokenPart.Member(it, names) } ?: BrokenPart.Unknown
    val pkg = signatureOf(line)?.substringBefore('/', "") ?: return BrokenPart.Unknown
    return BrokenPart.TopLevel(pkg.replace('.', '/'), names)
}

private fun isType(line: String): Boolean {
    val declared = line.substringBefore("//").substringBefore('(').substringBefore('{').substringBefore(" : ")
    return TYPE.containsMatchIn(declared) && !Regex("""\b(fun|val|var|field)\b""").containsMatchIn(declared)
}

/** The name of a type as compiled code gives it, from its line in a dump of the klibs or of the JVM. */
private fun typeOf(line: String): String? =
    signatureOf(line)?.let { jvmName(it) } ?: JVM_TYPE.find(line.substringBefore('{'))?.groupValues?.get(1)

/** The signature of a declaration of a klib (`a.b/Outer.Inner.member`), null in a dump of the JVM. */
private fun signatureOf(line: String): String? = KLIB_SIGNATURE.find(line)?.groupValues?.get(1)

private fun jvmName(signature: String): String = signature.substringBefore('/').replace('.', '/') + "/" + signature.substringAfter('/').replace('.', '$')

/** The names compiled code may give to a member, from its line in a dump. */
private fun namesOf(line: String): Set<String>? {
    val signature = signatureOf(line)
    if (signature == null) return JVM_MEMBER.find(line)?.let { setOf(memberName(it.groupValues[1])) }
    val name = signature.substringAfter('/').let { if (it.endsWith("<init>")) "<init>" else it.substringAfterLast('.') }
    val property = Regex("""^<[gs]et-(.+)>$""").find(name)?.groupValues?.get(1) ?: name.takeIf { PROPERTY.containsMatchIn(line.substringBefore("//")) }
        ?: return setOf(name)
    val capital = property.replaceFirstChar { it.uppercase() }
    return setOfNotNull(property, "get$capital", "set$capital", if (property.startsWith("is")) "set${property.removePrefix("is")}" else null)
}

/** The name of a member without what the compiler adds to it (the defaults, the classes of a value). */
internal fun memberName(name: String): String = name.substringBefore("\$default").substringBefore('-').ifEmpty { name }

/** The names of the supertypes a declaration of a klib names, without their type arguments. */
private fun supertypes(line: String): List<String> {
    val declared = line.substringBefore("//").substringBefore('{')
    return if (" : " !in declared) emptyList() else declared.substringAfter(" : ").split(',').map { it.trim().substringBefore('<') }
}

private fun shown(path: List<String>): String = path.joinToString(" > ") { it.substringBefore("//").trim().removeSuffix("{").trim() }

private val ABSTRACT = Regex("""\babstract (fun|val|var)\b""")
private val JVM_FIELD = Regex("""^public static final field """)
private val TYPE = Regex("""\b(class|interface|object)\b""")
private val PROPERTY = Regex("""\b(val|var) """)
private val KLIB_SIGNATURE = Regex("""// ([^|\s]+/[^|]*)\|""")
private val JVM_TYPE = Regex("""\b(?:interface class|@?interface|class) (\S+)""")
private val JVM_MEMBER = Regex("""\b(?:fun|field) (\S+)""")

/** A sealed type of a klib, by the name of its signature (`package/Outer.Inner`). */
private val SEALED = Regex("""^sealed (?:class|interface) .*// ([^|]+)\|""")
