import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.FieldVisitor
import org.objectweb.asm.Handle
import org.objectweb.asm.Label
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import java.io.File
import java.util.zip.ZipFile
import kotlin.system.exitProcess

private const val PAGEBOARD = "io/github/valerioisufi/pageboard/"

/** A class of Pageboard: what it is made of, and what it uses of the others. */
private class Type(val name: String, val jar: String, val parents: List<String>, val isConcrete: Boolean) {
    val members = mutableSetOf<String>()
    val abstractMembers = mutableSetOf<String>()

    /** The members used, as the class and `name+descriptor`. */
    val uses = mutableSetOf<Pair<String, String>>()
    val types = mutableSetOf<String>()
}

private fun read(jar: String, bytes: ByteArray): Type {
    lateinit var type: Type
    ClassReader(bytes).accept(object : ClassVisitor(Opcodes.ASM9) {
        override fun visit(version: Int, access: Int, name: String, signature: String?, superName: String?, interfaces: Array<String>?) {
            val concrete = access and (Opcodes.ACC_ABSTRACT or Opcodes.ACC_INTERFACE) == 0
            type = Type(name, jar, listOfNotNull(superName) + interfaces.orEmpty(), concrete)
            type.types += type.parents
        }

        override fun visitField(access: Int, name: String, descriptor: String, signature: String?, value: Any?): FieldVisitor? {
            type.members += name + descriptor
            return null
        }

        override fun visitMethod(access: Int, name: String, descriptor: String, signature: String?, exceptions: Array<String>?): MethodVisitor {
            if (access and Opcodes.ACC_ABSTRACT != 0) type.abstractMembers += name + descriptor
            type.members += name + descriptor
            return object : MethodVisitor(Opcodes.ASM9) {
                private fun use(owner: String, member: String) {
                    type.uses += owner to member
                }

                override fun visitMethodInsn(opcode: Int, owner: String, name: String, descriptor: String, isInterface: Boolean) = use(owner, name + descriptor)

                override fun visitFieldInsn(opcode: Int, owner: String, name: String, descriptor: String) = use(owner, name + descriptor)

                override fun visitTypeInsn(opcode: Int, name: String) {
                    type.types += name
                }

                override fun visitTryCatchBlock(start: Label, end: Label, handler: Label, name: String?) {
                    if (name != null) type.types += name
                }

                override fun visitInvokeDynamicInsn(name: String, descriptor: String, bootstrap: Handle, vararg arguments: Any?) {
                    for (handle in arguments.filterIsInstance<Handle>()) use(handle.owner, handle.name + handle.desc)
                }
            }
        }
    }, ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES)
    return type
}

/** Reads every class of Pageboard of the classpath and says which members and types used are nowhere. */
fun main(arguments: Array<String>) {
    val jars = System.getProperty("java.class.path").split(File.pathSeparator).map(::File).filter { it.name.startsWith("pageboard-") && it.extension == "jar" }
    val types = jars.flatMap { jar ->
        ZipFile(jar).use { zip ->
            zip.entries().asSequence().filter { it.name.startsWith(PAGEBOARD) && it.name.endsWith(".class") }
                .map { entry -> read(jar.name, zip.getInputStream(entry).readBytes()) }.toList()
        }
    }.associateBy { it.name }

    /** The classes of a class and of what it extends, null when one is outside Pageboard (it may have anything). */
    fun lineage(name: String): List<Type>? {
        val all = mutableListOf<Type>()
        val queue = ArrayDeque(listOf(name))
        var outside = false
        while (queue.isNotEmpty()) {
            val type = types[queue.removeFirst()]
            if (type == null) outside = true
            else {
                all += type
                queue += type.parents.filter { it != "java/lang/Object" }
            }
        }
        return if (outside) null else all
    }

    /** What every class has. */
    val ofObject = Any::class.java.declaredMethods.map { it.name }.toSet() + Object::class.java.declaredMethods.map { it.name }

    val problems = sortedSetOf<String>()
    var checked = 0
    for (type in types.values) {
        for (used in type.types.filter { it.startsWith(PAGEBOARD) && it !in types }) problems += "${type.jar}: ${type.name} uses the type $used, which is nowhere"
        for ((owner, member) in type.uses.filter { it.first.startsWith(PAGEBOARD) }) {
            checked++
            if (owner !in types) {
                problems += "${type.jar}: ${type.name} uses the type $owner, which is nowhere"
                continue
            }
            val all = lineage(owner) ?: continue
            if (all.none { member in it.members } && member.substringBefore('(') !in ofObject) {
                problems += "${type.jar}: ${type.name} uses $owner.$member, which is nowhere (${types.getValue(owner).jar})"
            }
        }
        // A method a type was given after the class that implements it was built
        if (type.isConcrete) lineage(type.name)?.let { all ->
            val written = all.flatMapTo(mutableSetOf()) { it.members - it.abstractMembers }
            for (parent in all) for (missing in parent.abstractMembers - written) {
                if (missing.substringBefore('(') !in ofObject) problems += "${type.jar}: ${type.name} does not implement ${parent.name}.$missing"
            }
        }
    }
    println("${jars.size} libraries of Pageboard, ${types.size} classes, $checked uses of one another:")
    println(jars.map { it.name.removeSuffix(".jar") }.sorted().joinToString())
    if (jars.size != arguments.single().toInt()) problems += "${jars.size} libraries on the classpath, of ${arguments.single()} that exist"
    problems.forEach { System.err.println(it) }
    if (problems.isNotEmpty()) exitProcess(1)
}
