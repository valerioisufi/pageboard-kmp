import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.Handle
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import org.objectweb.asm.commons.ClassRemapper
import org.objectweb.asm.commons.Remapper
import java.io.ByteArrayInputStream
import java.util.zip.ZipInputStream

private const val PAGEBOARD = "io/github/valerioisufi/pageboard/"

/**
 * What a module published uses of the others, from its compiled code (its jar, the classes of its
 * Android library) and the sources it compiles for iOS alone (GRASP Information Expert). The code
 * for iOS of the other source sets is the one compiled for the JVM.
 */
internal class ApiUses(archives: List<ByteArray>, private val iosSources: String) {
    /** The classes of Pageboard named, and the classes that name one, with what they extend. */
    private val types = mutableSetOf<String>()
    private val members = mutableSetOf<Pair<String, String>>()
    private val branches = mutableSetOf<String>()

    /** What each class of the module extends and implements. */
    val parents = mutableMapOf<String, List<String>>()

    /** Whether there was compiled code to read. */
    val isKnown: Boolean get() = parents.isNotEmpty()

    init {
        archives.forEach { readArchive(it) }
    }

    /** Whether this module uses [part], given what [extends] a class anywhere (itself with it). */
    fun uses(part: BrokenPart, extends: (String) -> Set<String>): Boolean = !isKnown || when (part) {
        is BrokenPart.Unknown -> true
        is BrokenPart.Type -> part.name in types || mentioned(simpleName(part.name))
        is BrokenPart.Member -> extends(part.owner).any { owner -> part.names.any { (owner to it) in members } } || iosUses(part.owner.substringBeforeLast('/'), part.names + simpleName(part.owner))
        is BrokenPart.TopLevel -> members.any { (owner, name) -> owner.substringBeforeLast('/') == part.pkg && name in part.names } || iosUses(part.pkg, part.names)
        is BrokenPart.Implementations -> (extends(part.type) - part.type).any { it in parents } || mentioned(simpleName(part.type))
        is BrokenPart.Branches -> extends(part.type).any { it in branches } || mentioned(simpleName(part.type))
    }

    private fun simpleName(type: String): String = type.substringAfterLast('/').substringAfterLast('$')

    private fun mentioned(word: String): Boolean = Regex("""(?<!\w)${Regex.escape(word)}(?!\w)""").containsMatchIn(iosSources)

    /** Whether the sources of iOS may use one of [names] of the package [pkg]: what has no name in a source counts with the package. */
    private fun iosUses(pkg: String, names: Set<String>): Boolean {
        if (iosSources.isEmpty()) return false
        val unnamed = names.any { it in OPERATORS || it.startsWith("component") }
        if (unnamed && pkg.replace('/', '.') in iosSources) return true
        return names.flatMap { listOf(it, it.removePrefix("get").replaceFirstChar { c -> c.lowercase() }, it.removePrefix("set").replaceFirstChar { c -> c.lowercase() }) }
            .filter { it.isNotEmpty() && it.first().isLetter() }.any { mentioned(it) }
    }

    private fun readArchive(bytes: ByteArray) {
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                when {
                    entry.name == "classes.jar" -> readArchive(zip.readBytes())
                    entry.name.endsWith(".class") && !entry.name.startsWith("META-INF/") -> readClass(zip.readBytes())
                }
            }
        }
    }

    private fun readClass(bytes: ByteArray) {
        val named = mutableSetOf<String>()
        val remapper = object : Remapper() {
            override fun map(internalName: String): String {
                named += internalName
                return internalName
            }
        }
        val reading = object : ClassVisitor(Opcodes.ASM9) {
            override fun visit(version: Int, access: Int, name: String, signature: String?, superName: String?, interfaces: Array<String>?) {
                parents[name] = listOfNotNull(superName) + interfaces.orEmpty()
            }

            override fun visitMethod(access: Int, name: String, descriptor: String, signature: String?, exceptions: Array<String>?): MethodVisitor =
                object : MethodVisitor(Opcodes.ASM9) {
                    private fun use(owner: String, member: String) {
                        if (owner.startsWith(PAGEBOARD)) members += owner to memberName(member)
                    }

                    override fun visitMethodInsn(opcode: Int, owner: String, name: String, descriptor: String, isInterface: Boolean) = use(owner, name)

                    override fun visitFieldInsn(opcode: Int, owner: String, name: String, descriptor: String) = use(owner, name)

                    override fun visitInvokeDynamicInsn(name: String, descriptor: String, bootstrap: Handle, vararg arguments: Any?) {
                        for (handle in arguments.filterIsInstance<Handle>()) use(handle.owner, handle.name)
                    }
                }
        }
        // The remapper hands every class it meets, in a descriptor or an instruction, and changes none
        ClassReader(bytes).accept(ClassRemapper(reading, remapper), ClassReader.SKIP_FRAMES)
        val ours = named.filter { it.startsWith(PAGEBOARD) }
        types += ours
        if ("kotlin/NoWhenBranchMatchedException" in named) branches += ours
    }

    private companion object {
        /** The functions called without their name. */
        val OPERATORS = setOf(
            "get", "set", "invoke", "plus", "minus", "times", "div", "rem", "unaryMinus", "unaryPlus", "not", "inc", "dec", "contains", "iterator",
            "next", "hasNext", "compareTo", "equals", "rangeTo", "rangeUntil", "plusAssign", "minusAssign", "timesAssign", "divAssign", "getValue", "setValue", "provideDelegate"
        )
    }
}

/** For every class, what extends it in [modules], directly or through another, itself with it. */
internal fun extenders(modules: Collection<ApiUses>): (String) -> Set<String> {
    val children = mutableMapOf<String, MutableSet<String>>()
    for (module in modules) for ((name, parents) in module.parents) for (parent in parents) children.getOrPut(parent) { mutableSetOf() } += name
    return { type ->
        val all = mutableSetOf(type)
        val queue = ArrayDeque(listOf(type))
        while (queue.isNotEmpty()) for (child in children[queue.removeFirst()].orEmpty()) if (all.add(child)) queue += child
        all
    }
}
