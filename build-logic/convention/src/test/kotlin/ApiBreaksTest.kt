import kotlin.test.Test
import kotlin.test.assertEquals

class ApiBreaksTest {
    private val jvm = """
        |public abstract interface class a/Store {
        |	public abstract fun read ()V
        |}
        |
        |public final class a/Mode : java/lang/Enum {
        |	public static final field ONE La/Mode;
        |}
        |
        |public final class a/Box {
        |	public fun <init> ()V
        |	public final fun getSize ()I
        |}
    """.trimMargin()

    private val klib = """
        |// Klib ABI Dump
        |final enum class a/Mode : kotlin/Enum<a/Mode> { // a/Mode|null[0]
        |    enum entry ONE // a/Mode.ONE|null[0]
        |}
        |
        |sealed interface a/Shape { // a/Shape|null[0]
        |    final class Round : a/Shape { // a/Shape.Round|null[0]
        |        constructor <init>() // a/Shape.Round.<init>|<init>(){}[0]
        |    }
        |}
    """.trimMargin()

    private fun breaks(dump: String, change: (String) -> String) = apiBreaks(dump, change(dump).also { check(it != dump) }).size

    @Test
    fun theSameDumpBreaksNothing() = assertEquals(emptyList(), apiBreaks(jvm, jvm) + apiBreaks(klib, klib))

    @Test
    fun aMemberGone() = assertEquals(1, breaks(jvm) { it.replace("\tpublic final fun getSize ()I\n", "") })

    @Test
    fun aMemberThatMovesToAnotherType() = assertEquals(
        1,
        breaks(jvm) { it.replace("\tpublic final fun getSize ()I\n", "").replace("La/Mode;\n}", "La/Mode;\n}\n\npublic final class a/Other {\n\tpublic final fun getSize ()I\n}") }
    )

    @Test
    fun aMemberAdded() = assertEquals(0, breaks(jvm) { it.replace("()I\n", "()I\n\tpublic final fun getName ()I\n") })

    @Test
    fun anAbstractMemberAdded() = assertEquals(1, breaks(jvm) { it.replace("read ()V\n", "read ()V\n\tpublic abstract fun write ()V\n") })

    @Test
    fun anInterfaceAdded() = assertEquals(0, breaks(jvm) { "$it\n\npublic abstract interface class a/New {\n\tpublic abstract fun read ()V\n}\n" })

    @Test
    fun anEntryOfAnEnumAdded() {
        assertEquals(1, breaks(jvm) { it.replace("ONE La/Mode;\n", "ONE La/Mode;\n\tpublic static final field TWO La/Mode;\n") })
        assertEquals(1, breaks(klib) { it.replace("a/Mode.ONE|null[0]\n", "a/Mode.ONE|null[0]\n    enum entry TWO // a/Mode.TWO|null[0]\n") })
    }

    @Test
    fun aSubtypeOfASealedTypeAdded() {
        assertEquals(1, breaks(klib) { "$it\nfinal class a/Square : a/Shape { // a/Square|null[0]\n}\n" })
        assertEquals(0, breaks(klib) { "$it\nfinal class a/Square : a/Other { // a/Square|null[0]\n}\n" })
    }
}
