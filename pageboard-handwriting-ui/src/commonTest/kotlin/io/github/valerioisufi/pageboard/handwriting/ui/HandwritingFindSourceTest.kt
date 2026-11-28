package io.github.valerioisufi.pageboard.handwriting.ui

import io.github.valerioisufi.pageboard.canvas.controller.DocumentFind
import io.github.valerioisufi.pageboard.canvas.controller.FindSource
import io.github.valerioisufi.pageboard.handwriting.InkReading
import io.github.valerioisufi.pageboard.model.Document
import io.github.valerioisufi.pageboard.model.StrokePoint
import io.github.valerioisufi.pageboard.model.StrokeTool
import io.github.valerioisufi.pageboard.model.change.AddElements
import io.github.valerioisufi.pageboard.model.change.DocumentSession
import io.github.valerioisufi.pageboard.model.change.StrokeData
import io.github.valerioisufi.pageboard.model.ink.blockKey
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The places of the handwriting read, for the search of the document (see `docs/plans/find-replace.md`). */
class HandwritingFindSourceTest {

    /** A word of [letters] letters 5 mm high at ([x], [y]), its strokes named after [name]. */
    private fun word(name: String, x: Float, y: Float, letters: Int) = (0 until letters).map { i ->
        StrokeData(
            "$name$i",
            (0..6).map { k -> StrokePoint(x + i * 4f + k * 0.4f, y + if (k % 2 == 0) 0f else 5f, 0.5f, k * 8L) },
            StrokeTool.PRESSURE_PEN,
            0.5f,
            0xFF000000.toInt()
        )
    }

    /** A document of one page holding [strokes]. */
    private fun documentOf(strokes: List<StrokeData>): Document {
        val document = Document()
        DocumentSession(document).submit(AddElements(document.pages[0].id, strokes))
        return document
    }

    private suspend fun FindSource.find(document: Document, query: String) =
        matches(document, document.pages[0], 0, FindSource.fold(query))

    @Test
    fun aWordReadIsFoundOnItsLine() = runTest {
        // Two lines of one block: "ciao" at 10 mm, "mondo" at 20 mm
        val strokes = word("a", 10f, 10f, 4) + word("b", 10f, 20f, 5)
        val document = documentOf(strokes)
        val key = blockKey(strokes.map { it.id })
        val source = HandwritingFindSource({ mapOf(key to InkReading("ciao\nMondo", searchText = "ciao\nMondo\nmendo")) })

        val match = source.find(document, "mondo").single()

        assertEquals(DocumentFind.Source.HANDWRITING, match.source)
        assertEquals(key, match.elementId)
        assertFalse(match.isCandidate)
        assertFalse(match.isReplaceable)
        // The second line only
        val rect = match.rects.single()
        assertTrue(rect.top >= 19f && rect.bottom <= 26f, "on the line of mondo: $rect")
        assertEquals("Mondo", match.context.text)
    }

    @Test
    fun aWordAmongTheOtherReadingsIsFoundAsMaybeOnItsBlock() = runTest {
        val strokes = word("a", 10f, 10f, 4) + word("b", 10f, 20f, 5)
        val document = documentOf(strokes)
        val key = blockKey(strokes.map { it.id })
        val source = HandwritingFindSource({ mapOf(key to InkReading("ciao\nmondo", searchText = "ciao cia0\nmondo mendo")) })

        val match = source.find(document, "mendo").single()

        assertTrue(match.isCandidate)
        val rect = match.rects.single()
        assertTrue(rect.top <= 10.5f && rect.bottom >= 24.5f, "the whole block: $rect")
    }

    @Test
    fun linesNotAgreeingWithTheReadingGiveTheBlock() = runTest {
        val strokes = word("a", 10f, 10f, 4) + word("b", 10f, 20f, 5)
        val document = documentOf(strokes)
        val key = blockKey(strokes.map { it.id })
        // A reader of blocks read the two lines as one
        val source = HandwritingFindSource({ mapOf(key to InkReading("ciao mondo")) })

        val rect = source.find(document, "mondo").single().rects.single()
        assertTrue(rect.top <= 10.5f && rect.bottom >= 24.5f, "the whole block: $rect")
    }

    @Test
    fun aBlockNotReadIsNotFound() = runTest {
        val strokes = word("a", 10f, 10f, 4)
        val document = documentOf(strokes)
        val source = HandwritingFindSource({ mapOf("another block" to InkReading("ciao")) })

        assertTrue(source.find(document, "ciao").isEmpty())
        assertTrue(HandwritingFindSource({ emptyMap() }).find(document, "ciao").isEmpty())
    }

    @Test
    fun aWordIsMarkedOnItsStrokesWhenTheGapsTellTheWords() = runTest {
        // "ciao" (x 10 to 24.4) and "mondo" (x 32 to 50.4) on one line
        val strokes = word("a", 10f, 10f, 4) + word("b", 32f, 10f, 5)
        val document = documentOf(strokes)
        val key = blockKey(strokes.map { it.id })
        val source = HandwritingFindSource({ mapOf(key to InkReading("ciao mondo")) })

        val rect = source.find(document, "mondo").single().rects.single()
        assertEquals(32f, rect.left, 0.01f)
        assertEquals(50.4f, rect.right, 0.01f)
        val both = source.find(document, "o mo").single().rects.single()
        assertEquals(10f, both.left, 0.01f, "a place over two words: both")
        assertEquals(50.4f, both.right, 0.01f)
    }
}
