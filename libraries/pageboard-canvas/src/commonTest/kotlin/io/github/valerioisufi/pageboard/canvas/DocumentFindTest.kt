package io.github.valerioisufi.pageboard.canvas

import androidx.compose.ui.graphics.Canvas
import io.github.valerioisufi.pageboard.canvas.controller.DocumentFind
import io.github.valerioisufi.pageboard.canvas.controller.FindSource
import io.github.valerioisufi.pageboard.model.geometry.Rect
import io.github.valerioisufi.pageboard.canvas.controller.PageboardController
import io.github.valerioisufi.pageboard.canvas.render.tile.TextBlockLayout
import io.github.valerioisufi.pageboard.canvas.render.tile.TextFace
import io.github.valerioisufi.pageboard.canvas.render.tile.TextFormula
import io.github.valerioisufi.pageboard.canvas.render.tile.TextTileAdapter
import io.github.valerioisufi.pageboard.canvas.render.tile.TextWord
import io.github.valerioisufi.pageboard.model.Document
import io.github.valerioisufi.pageboard.model.TextElement
import io.github.valerioisufi.pageboard.model.change.AddElements
import io.github.valerioisufi.pageboard.model.geometry.Matrix2D
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/** Finding a text in the document open (see `docs/plans/find-in-document.md`). */
class DocumentFindTest {

    /**
     * Lays a text out as the editor shows it, simplified: the notation `**` taken away (the bold a
     * word of its own, as a style of its own is), a formula `$…$` a box as wide as its source, a line
     * of the source a line of 10 mm, each character 2 mm wide; each word and formula with where it is
     * in the source.
     */
    private class WordsAdapter : TextTileAdapter {
        override fun drawText(canvas: Canvas, text: TextElement, mmToCanvas: Matrix2D, paperColor: Int) {}
        override fun layout(text: TextElement, paperColor: Int): TextBlockLayout {
            val words = ArrayList<TextWord>()
            val formulas = ArrayList<TextFormula>()
            var lineStart = 0
            for ((line, source) in text.text.split('\n').withIndex()) {
                var left = 0f
                val top = line * 10f
                // The parts between the delimiters, each with its offset in the source
                for (part in Regex("""\*\*|\$([^$]+)\$|[^$*]+|\*""").findAll(source)) {
                    if (part.value == "**") continue
                    val formula = part.groups[1]
                    if (formula != null) {
                        val at = lineStart + formula.range.first
                        formulas += TextFormula(formula.value, 0, left, top, formula.value.length * 2f, 10f, at, at + formula.value.length)
                        left += formula.value.length * 2f
                        continue
                    }
                    for (word in Regex("""^\s+|\S+\s*""").findAll(part.value)) {
                        val at = lineStart + part.range.first + word.range.first
                        words += TextWord(word.value, TextFace.REGULAR, 12f, 0, left, top + 8f, word.value.length * 2f, top, top + 10f, sourceStart = at)
                        left += word.value.length * 2f
                    }
                }
                lineStart += source.length + 1
            }
            return TextBlockLayout(words, formulas, (lineStart / 10 + 1) * 10f)
        }
    }

    private fun TestScope.controller(vararg pages: List<String>): PageboardController {
        val document = Document()
        repeat(pages.size - 1) { document.addPage() }
        val controller = PageboardController(document = document, coroutineScope = backgroundScope)
        controller.viewport.setSize(800f, 1200f)
        controller.tileManager.tileRenderer.textAdapter = WordsAdapter()
        for ((index, texts) in pages.withIndex()) {
            val page = document.pages[index]
            val elements = texts.mapIndexed { k, source -> TextElement().apply { text = source; x = 10f; y = 20f + 40f * k; width = 150f; fontSize = 12f } }
            if (elements.isNotEmpty()) controller.session.submit(AddElements.of(page, elements))
        }
        return controller
    }

    @Test
    fun thePlacesAreFoundInTheOrderOfThePagesWithoutCapitalsOrAccents() = runTest(UnconfinedTestDispatcher()) {
        val controller = controller(listOf("Il **teorema** di Rolle", "Città e citta"), listOf("Un altro TEOREMA"))
        val find = controller.find
        find.open()
        find.search("teorema")
        advanceUntilIdle()
        assertEquals(listOf(0, 1), find.matches.map { it.pageIndex })
        assertEquals(0, find.current, "the first one shown")
        find.search("citta")
        advanceUntilIdle()
        assertEquals(2, find.matches.size, "città and citta")
        find.close()
    }

    @Test
    fun aPlaceIsWhereItsWordsAreShownOnThePage() = runTest(UnconfinedTestDispatcher()) {
        val controller = controller(listOf("Il **teorema** di Rolle"))
        val find = controller.find
        find.open()
        find.search("teorema di")
        advanceUntilIdle()
        val match = find.matches.single()
        assertEquals(DocumentFind.Source.TEXT, match.source)
        // "Il " is 3 characters (6 mm), "teorema di" 10 (20 mm), on the first line of the box at (10, 20)
        val rect = match.rects.single()
        assertEquals(16f, rect.left, 0.01f)
        assertEquals(36f, rect.right, 0.01f)
        assertEquals(20f, rect.top, 0.01f)
        assertEquals(30f, rect.bottom, 0.01f)
        find.close()
    }

    @Test
    fun aPlaceOverTwoLinesHasARectangleEach() = runTest(UnconfinedTestDispatcher()) {
        val controller = controller(listOf("fine della\nriga"))
        val find = controller.find
        find.open()
        find.search("della riga")
        advanceUntilIdle()
        assertEquals(2, find.matches.single().rects.size)
        find.close()
    }

    @Test
    fun nextAndPreviousGoRound() = runTest(UnconfinedTestDispatcher()) {
        val controller = controller(listOf("a x a"), listOf("a"))
        val find = controller.find
        find.open()
        find.search("a")
        advanceUntilIdle()
        assertEquals(3, find.matches.size)
        assertEquals(0, find.current)
        find.next()
        find.next()
        assertEquals(2, find.current)
        find.next()
        assertEquals(0, find.current, "after the last, the first")
        find.previous()
        assertEquals(2, find.current, "before the first, the last")
        find.close()
    }

    @Test
    fun aChangeOfTheDocumentIsFoundAgainAndClosingTakesThePlacesAway() = runTest(UnconfinedTestDispatcher()) {
        val controller = controller(listOf("uno"))
        val find = controller.find
        find.open()
        find.search("due")
        advanceUntilIdle()
        assertTrue(find.matches.isEmpty())
        assertFalse(find.isSearching)
        val page = controller.document.pages[0]
        val added = TextElement().apply { text = "due"; x = 10f; y = 100f; width = 150f; fontSize = 12f }
        controller.session.submit(AddElements.of(page, listOf(added)))
        // After the document stayed unchanged a while
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(1, find.matches.size)
        find.close()
        assertTrue(find.matches.isEmpty())
        assertFalse(find.isOpen)
    }

    @Test
    fun emptyOrBlankFindsNothing() = runTest(UnconfinedTestDispatcher()) {
        val controller = controller(listOf("a b"))
        controller.find.open()
        controller.find.search("   ")
        advanceUntilIdle()
        assertTrue(controller.find.matches.isEmpty())
        controller.find.close()
    }

    @Test
    fun aFormulaIsFoundByItsSourceOnItsBox() = runTest(UnconfinedTestDispatcher()) {
        val controller = controller(listOf("Sia ${'$'}x^2+1${'$'} positivo"))
        val find = controller.find
        find.open()
        find.search("x^2")
        advanceUntilIdle()
        val match = find.matches.single()
        assertEquals(DocumentFind.Source.FORMULA, match.source)
        // "Sia " is 4 characters (8 mm): the box of the formula, 5 characters (10 mm)
        val rect = match.rects.single()
        assertEquals(18f, rect.left, 0.01f)
        assertEquals(28f, rect.right, 0.01f)
        assertEquals(5..7, match.sourceRange, "x^2 in the source, after the dollar")
        assertEquals("x^2", match.context.text)
        find.close()
    }

    @Test
    fun aPlaceAcrossTheNotationIsFoundAndNotReplaceable() = runTest(UnconfinedTestDispatcher()) {
        val controller = controller(listOf("Il te**ore**ma"))
        val find = controller.find
        find.open()
        find.search("teorema")
        advanceUntilIdle()
        val match = find.matches.single()
        assertNull(match.sourceRange)
        assertFalse(match.isReplaceable)
        find.search("ore")
        advanceUntilIdle()
        assertEquals(7..9, find.matches.single().sourceRange, "inside the bold, one run of the source")
        find.close()
    }

    @Test
    fun aPlaceOverTwoLinesIsOneRunOfTheSource() = runTest(UnconfinedTestDispatcher()) {
        val controller = controller(listOf("fine della\nriga"))
        val find = controller.find
        find.open()
        find.search("della riga")
        advanceUntilIdle()
        assertEquals(5..14, find.matches.single().sourceRange, "the line break of the source a space shown")
        find.close()
    }

    @Test
    fun theContextIsTheWordsAroundThePlace() {
        val text = "Nel primo capitolo si dimostra il teorema fondamentale del calcolo integrale con cura"
        val start = text.indexOf("teorema")
        val context = DocumentFind.Context.of(text, start, start + 7, around = 20)
        assertEquals("teorema", context.text)
        assertEquals("…si dimostra il ", context.before)
        assertEquals(" fondamentale del…", context.after)
        val whole = DocumentFind.Context.of("a teorema b", 2, 9)
        assertEquals("a ", whole.before)
        assertEquals(" b", whole.after)
    }

    private fun PageboardController.texts() = document.pages.flatMap { page -> page.texts.map { it.text } }

    @Test
    fun replaceChangesTheCurrentPlaceAndShowsTheNext() = runTest(UnconfinedTestDispatcher()) {
        val controller = controller(listOf("il lemma e il **lemma**"), listOf("un lemma"))
        val find = controller.find
        find.open()
        find.search("lemma")
        advanceUntilIdle()
        assertEquals(3, find.matches.size)
        find.replace("teorema")
        advanceUntilIdle()
        assertEquals(listOf("il teorema e il **lemma**", "un lemma"), controller.texts())
        assertEquals(2, find.matches.size)
        assertEquals(0, find.current, "the next one: the bold lemma")
        assertEquals(controller.document.pages[0].texts.single().id, find.matches[find.current].elementId)
        find.replace("teorema")
        advanceUntilIdle()
        assertEquals("il teorema e il **teorema**", controller.texts()[0], "inside the bold, the notation kept")
        assertEquals(1, find.matches[find.current].pageIndex, "then the one of the next page")
        controller.undo()
        assertEquals("il teorema e il **lemma**", controller.texts()[0], "one undo a replacement")
        find.close()
    }

    @Test
    fun aReplacementHoldingWhatIsLookedForIsNotFoundAgainFirst() = runTest(UnconfinedTestDispatcher()) {
        val controller = controller(listOf("a b a"))
        val find = controller.find
        find.open()
        find.search("a")
        advanceUntilIdle()
        find.replace("aa")
        advanceUntilIdle()
        assertEquals("aa b a", controller.texts()[0])
        assertEquals(5, find.matches[find.current].sourceRange?.first, "the second a, not the replacement")
        find.close()
    }

    @Test
    fun replaceAllIsOneChangeAndLeavesWhatCannotBeReplaced() = runTest(UnconfinedTestDispatcher()) {
        val controller = controller(listOf("Il teorema, il te**ore**ma", "${'$'}teorema^2${'$'} e teorema"), listOf("teorema"))
        val find = controller.find
        find.open()
        find.search("teorema")
        advanceUntilIdle()
        assertEquals(5, find.matches.size)
        assertEquals(4, find.replaceAll("lemma"))
        assertEquals(listOf("Il lemma, il te**ore**ma", "${'$'}lemma^2${'$'} e lemma", "lemma"), controller.texts())
        advanceUntilIdle()
        assertEquals(1, find.matches.size, "the place across the notation is left")
        controller.undo()
        assertEquals(listOf("Il teorema, il te**ore**ma", "${'$'}teorema^2${'$'} e teorema", "teorema"), controller.texts(), "one undo for all of them")
        find.close()
    }

    @Test
    fun aTextBeingWrittenIsFinishedBeforeItIsReplaced() = runTest(UnconfinedTestDispatcher()) {
        val controller = controller(listOf())
        controller.textEditorManager.startNewText(0, 20f, 20f)
        controller.textEditorManager.updateValue(androidx.compose.ui.text.input.TextFieldValue("scritto ora"))
        val find = controller.find
        find.open()
        find.search("ora")
        advanceUntilIdle()
        assertEquals(1, find.replaceAll("adesso"))
        assertFalse(controller.textEditorManager.isEditing, "the text finished first")
        assertEquals(listOf("scritto adesso"), controller.texts())
        find.close()
    }

    @Test
    fun aReadOnlyDocumentIsNotReplaced() = runTest(UnconfinedTestDispatcher()) {
        val controller = controller(listOf("uno"))
        controller.session.isReadOnly = true
        val find = controller.find
        find.open()
        find.showReplace(true)
        assertFalse(find.isReplaceShown)
        find.search("uno")
        advanceUntilIdle()
        assertEquals(0, find.replaceAll("due"))
        find.replace("due")
        assertEquals(listOf("uno"), controller.texts())
        find.close()
    }

    @Test
    fun thePlacesOfTheSourcesFollowThoseOfTheTextsAndAFailingSourceFindsNothing() = runTest(UnconfinedTestDispatcher()) {
        val controller = controller(listOf("una nota"))
        val find = controller.find
        find.sources = listOf(
            FindSource { _, page, index, query ->
                if (query == "nota") listOf(DocumentFind.Match(page.id, index, "block", DocumentFind.Source.HANDWRITING, 0, 4, listOf(Rect(0f, 0f, 10f, 10f))))
                else emptyList()
            },
            FindSource { _, _, _, _ -> error("broken") }
        )
        find.open()
        find.search("NOTA")
        advanceUntilIdle()
        assertEquals(listOf(DocumentFind.Source.TEXT, DocumentFind.Source.HANDWRITING), find.matches.map { it.source })
        assertEquals(1, find.replaceAll("pagina"), "the handwriting is not replaced")
        find.close()
    }
}
