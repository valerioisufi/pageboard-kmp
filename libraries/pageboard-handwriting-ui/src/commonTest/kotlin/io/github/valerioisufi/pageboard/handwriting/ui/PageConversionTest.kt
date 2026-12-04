package io.github.valerioisufi.pageboard.handwriting.ui

import io.github.valerioisufi.pageboard.canvas.controller.PageboardController
import io.github.valerioisufi.pageboard.handwriting.HandwritingEngines
import io.github.valerioisufi.pageboard.handwriting.HandwritingReading
import io.github.valerioisufi.pageboard.handwriting.InkReading
import io.github.valerioisufi.pageboard.handwriting.InkSample
import io.github.valerioisufi.pageboard.handwriting.MathInkRecognizer
import io.github.valerioisufi.pageboard.handwriting.TextInkRecognizer
import io.github.valerioisufi.pageboard.model.Document
import io.github.valerioisufi.pageboard.model.StrokePoint
import io.github.valerioisufi.pageboard.model.StrokeTool
import io.github.valerioisufi.pageboard.model.TextElement
import io.github.valerioisufi.pageboard.model.change.AddElements
import io.github.valerioisufi.pageboard.model.change.StrokeData
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/** A handwritten page converted into one text box (see `docs/plans/page-to-text.md`). */
class PageConversionTest {
    /** Reads a line as the word of its first stroke (the name before its number). */
    private class Reader : TextInkRecognizer {
        val words = mutableMapOf<Float, String>()
        override val version = "fake"
        override suspend fun languages() = setOf("it")
        override suspend fun recognize(ink: InkSample, language: String, context: String): InkReading? {
            val top = ink.strokes.first().minOf { it.y }
            return words.entries.firstOrNull { (y, _) -> kotlin.math.abs(y - top) < 3f }?.value?.let { InkReading(it) }
        }
    }

    private class Formulas : MathInkRecognizer {
        override val version = "fake"
        override suspend fun recognize(ink: InkSample) = InkReading("x^2")
    }

    /** A word of [letters] letters 5 mm high at ([x], [y]). */
    private fun word(name: String, x: Float, y: Float, letters: Int) = (0 until letters).map { i ->
        StrokeData("$name$i", (0..6).map { k -> StrokePoint(x + i * 4f + k * 0.4f, y + if (k % 2 == 0) 0f else 5f) }, StrokeTool.PRESSURE_PEN, 0.5f, 0)
    }

    private class Scene(val controller: PageboardController, val reader: Reader, val pages: PageConversion)

    private fun TestScope.scene(formulas: Boolean = false, vararg strokes: List<StrokeData>): Scene {
        val controller = PageboardController(document = Document(), coroutineScope = backgroundScope)
        controller.session.submit(AddElements(controller.document.pages[0].id, strokes.flatMap { it }))
        val reader = Reader()
        val engines = HandwritingEngines(listOf(reader), math = if (formulas) Formulas() else null)
        return Scene(controller, reader, PageConversion(HandwritingConversion(HandwritingReading(engines)) { "it" }))
    }

    @Test
    fun theBlocksAreReadInOrderAndBecomeOneTextBoxInOneChange() = runTest {
        // Three blocks far apart: a title, then two paragraphs (the second written first)
        val scene = scene(false, word("c", 10f, 120f, 3), word("a", 10f, 20f, 4), word("b", 10f, 70f, 5))
        scene.reader.words[20f] = "Titolo"
        scene.reader.words[70f] = "primo"
        scene.reader.words[120f] = "secondo"
        val document = scene.controller.document

        val blocks = scene.pages.read(document, 0)
        assertEquals(listOf("Titolo", "primo", "secondo"), blocks.map { it.reading?.text })
        val box = assertNotNull(scene.pages.replace(scene.controller.ports.document, document.pages[0].id, blocks, blocks.map { it.reading!!.text }))

        val page = document.pages[0]
        assertTrue(page.strokes.isEmpty())
        assertEquals("Titolo\n\nprimo\n\nsecondo", page.texts.single().text)
        assertEquals(10f, box.x, 0.5f)
        assertEquals(20f, box.y, 0.5f)
        assertTrue(box.width >= PageConversion.MIN_WIDTH_SHARE * page.widthMm - 0.01f, "wide enough: ${box.width}")
        scene.controller.undo()
        assertEquals(12, document.pages[0].strokes.size, "one undo")
        assertTrue(document.pages[0].texts.isEmpty())
    }

    @Test
    fun aFormulaBlockIsADisplayFormulaAndABlockKeptAsInkStays() = runTest {
        val scene = scene(true, word("a", 10f, 20f, 4), word("b", 10f, 70f, 3), word("c", 10f, 120f, 2))
        scene.reader.words[20f] = "Sia"
        scene.reader.words[70f] = "xz"
        scene.reader.words[120f] = "nota"
        val document = scene.controller.document
        val read = scene.pages.read(document, 0)
        // The reader of formulas reads every block as x^2: proposed as a formula
        assertTrue(read.all { it.kind == ConvertedBlock.Kind.FORMULA })
        val blocks = listOf(
            ConvertedBlock(read[0].strokes, read[0].reading, ConvertedBlock.Kind.TEXT),
            read[1],
            ConvertedBlock(read[2].strokes, read[2].reading, ConvertedBlock.Kind.INK)
        )
        scene.pages.replace(scene.controller.ports.document, document.pages[0].id, blocks, listOf("Sia", "x^2", "nota"))
        val page = document.pages[0]
        assertEquals("Sia\n\n$$" + "x^2" + "$$", page.texts.single().text)
        assertEquals(setOf("c0", "c1"), page.strokes.map { it.id }.toSet(), "the block kept as ink")
    }

    @Test
    fun aBlockNotReadIsInkAndNothingToConvertChangesNothing() = runTest {
        val scene = scene(false, word("a", 10f, 20f, 4))
        val document = scene.controller.document
        val blocks = scene.pages.read(document, 0)
        assertEquals(listOf(ConvertedBlock.Kind.INK), blocks.map { it.kind })
        assertNull(scene.pages.replace(scene.controller.ports.document, document.pages[0].id, blocks, listOf("")))
        assertEquals(4, document.pages[0].strokes.size)
    }

    @Test
    fun aReadOnlyDocumentIsNotChanged() = runTest {
        val scene = scene(false, word("a", 10f, 20f, 4))
        scene.reader.words[20f] = "ciao"
        val document = scene.controller.document
        val blocks = scene.pages.read(document, 0)
        scene.controller.session.isReadOnly = true
        runCurrent()
        assertNull(scene.pages.replace(scene.controller.ports.document, document.pages[0].id, blocks, listOf("ciao")))
        assertEquals(4, document.pages[0].strokes.size)
        assertTrue(document.pages[0].texts.none { it is TextElement && it.text == "ciao" })
    }
}
