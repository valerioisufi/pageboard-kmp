import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private const val ROOT = "io/github/valerioisufi/pageboard/"

class ApiUsesTest {
    /** A jar with the class `User`, which extends [parent] and calls [calls] (owner to member). */
    private fun jar(name: String = "User", parent: String = "java/lang/Object", calls: List<Pair<String, String>> = emptyList(), knowsAll: Boolean = false): ByteArray {
        val writer = ClassWriter(0)
        writer.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, "$ROOT$name", null, parent, null)
        writer.visitMethod(Opcodes.ACC_PUBLIC, "run", "()V", null, null).apply {
            visitCode()
            for ((owner, member) in calls) visitMethodInsn(Opcodes.INVOKEVIRTUAL, owner, member, "()V", false)
            if (knowsAll) visitTypeInsn(Opcodes.NEW, "kotlin/NoWhenBranchMatchedException")
            visitInsn(Opcodes.RETURN)
            visitMaxs(1, 1)
            visitEnd()
        }
        writer.visitEnd()
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { zip ->
            zip.putNextEntry(ZipEntry("$ROOT$name.class"))
            zip.write(writer.toByteArray())
        }
        return bytes.toByteArray()
    }

    private fun uses(part: BrokenPart, jar: ByteArray, ios: String = "", vararg others: ByteArray): Boolean {
        val module = ApiUses(listOf(jar), ios)
        return module.uses(part, extenders(listOf(module) + others.map { ApiUses(listOf(it), "") }))
    }

    private val copy = BrokenPart.Member("${ROOT}model/Box", setOf("copy"))

    @Test
    fun aMemberCalled() {
        assertTrue(uses(copy, jar(calls = listOf("${ROOT}model/Box" to "copy"))))
        assertTrue(uses(copy, jar(calls = listOf("${ROOT}model/Box" to "copy\$default"))))
        assertTrue(uses(copy, jar(calls = listOf("${ROOT}model/Box" to "copy-abc123"))))
        assertFalse(uses(copy, jar(calls = listOf("${ROOT}model/Box" to "getSize"))))
        assertFalse(uses(copy, jar(calls = listOf("${ROOT}model/Other" to "copy"))))
    }

    @Test
    fun aMemberCalledOnWhatExtendsItsType() =
        assertTrue(uses(copy, jar(calls = listOf("${ROOT}Wide" to "copy")), "", jar(name = "Wide", parent = "${ROOT}model/Box")))

    @Test
    fun aTypeNamed() {
        assertTrue(uses(BrokenPart.Type("${ROOT}model/Box"), jar(calls = listOf("${ROOT}model/Box" to "getSize"))))
        assertFalse(uses(BrokenPart.Type("${ROOT}model/Box"), jar()))
    }

    @Test
    fun aTypeImplemented() {
        assertTrue(uses(BrokenPart.Implementations("${ROOT}model/Box"), jar(parent = "${ROOT}model/Box")))
        assertFalse(uses(BrokenPart.Implementations("${ROOT}model/Box"), jar(calls = listOf("${ROOT}model/Box" to "getSize"))))
    }

    @Test
    fun aWhenThatKnowsAllTheCases() {
        val calls = listOf("${ROOT}model/Mode" to "ordinal")
        assertTrue(uses(BrokenPart.Branches("${ROOT}model/Mode"), jar(calls = calls, knowsAll = true)))
        assertFalse(uses(BrokenPart.Branches("${ROOT}model/Mode"), jar(calls = calls)))
    }

    @Test
    fun aFunctionOutsideClasses() =
        assertTrue(uses(BrokenPart.TopLevel("${ROOT}model", setOf("doubled")), jar(calls = listOf("${ROOT}model/BoxKt" to "doubled"))))

    @Test
    fun theSourcesOfIos() {
        assertTrue(uses(copy, jar(), "val a = b.copy(size = 1)"))
        assertFalse(uses(copy, jar(), "val a = 1"))
        val component = BrokenPart.Member("${ROOT}model/Box", setOf("component1"))
        assertTrue(uses(component, jar(), "import io.github.valerioisufi.pageboard.model.other\nval (a, b) = c"))
        assertFalse(uses(component, jar(), "val (a, b) = c"))
    }

    @Test
    fun whatIsNotKnownCountsAsUsed() {
        assertTrue(uses(BrokenPart.Unknown, jar()))
        assertTrue(ApiUses(emptyList(), "").uses(copy) { setOf(it) })
    }
}
