package io.github.valerioisufi.pageboard.canvas

import io.github.valerioisufi.pageboard.canvas.controller.PageboardController
import io.github.valerioisufi.pageboard.canvas.controller.ScribbleEraser
import io.github.valerioisufi.pageboard.model.Document
import io.github.valerioisufi.pageboard.model.StrokePoint
import io.github.valerioisufi.pageboard.model.StrokeTool
import io.github.valerioisufi.pageboard.model.change.AddElements
import io.github.valerioisufi.pageboard.model.change.StrokeData
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest

/** A scribble over strokes erasing them (see `docs/plans/live-handwriting.md`). */
class ScribbleEraserTest {

    /** A word of [letters] letters 5 mm high at ([x], [y]). */
    private fun word(name: String, x: Float, y: Float, letters: Int) = (0 until letters).map { i ->
        StrokeData("$name$i", (0..6).map { k -> StrokePoint(x + i * 4f + k * 0.4f, y + if (k % 2 == 0) 0f else 5f) }, StrokeTool.PRESSURE_PEN, 0.5f, 0)
    }

    /** A scribble over the box from ([x], [y]), [width] wide and 5 mm high, six turns. */
    private fun scribble(x: Float, y: Float, width: Float) = (0..6).flatMap { way ->
        (0..10).map { k ->
            val t = k / 10f
            StrokePoint(if (way % 2 == 0) x + width * t else x + width * (1f - t), y + way * 0.8f + t * 0.8f)
        }
    }

    private fun TestScope.controller(vararg strokes: List<StrokeData>): PageboardController {
        val controller = PageboardController(document = Document(), coroutineScope = backgroundScope)
        controller.viewport.setSize(800f, 1200f)
        controller.session.submit(AddElements(controller.document.pages[0].id, strokes.flatMap { it }))
        return controller
    }

    private fun PageboardController.strokeIds() = document.pages[0].strokes.map { it.id }.toSet()

    @Test
    fun theStrokesCoveredAreErasedInOneChangeAndPutBack() = runTest(UnconfinedTestDispatcher()) {
        val controller = controller(word("a", 10f, 10f, 4), word("b", 60f, 10f, 3))
        val told = backgroundScope.launch { controller.scribbleEraser.erased.first() }
        val erased = mutableListOf<ScribbleEraser.Erased>()
        backgroundScope.launch { controller.scribbleEraser.erased.collect { erased += it } }

        assertTrue(controller.scribbleEraser.erase(scribble(9f, 10f, 17f), 0, StrokeTool.PRESSURE_PEN))

        assertEquals(setOf("b0", "b1", "b2"), controller.strokeIds(), "the first word erased, the other kept")
        assertEquals(4, erased.single().count)
        controller.undo()
        assertEquals(7, controller.strokeIds().size, "one undo")
        controller.redo()
        controller.scribbleEraser.restore(erased.single())
        assertEquals(7, controller.strokeIds().size, "put back by the message")
        told.cancel()
    }

    @Test
    fun aScribbleOverNothingOrNotEnoughIsAStroke() = runTest(UnconfinedTestDispatcher()) {
        val controller = controller(word("a", 10f, 10f, 4))
        assertFalse(controller.scribbleEraser.erase(scribble(100f, 100f, 17f), 0, StrokeTool.PRESSURE_PEN), "over nothing")
        // Over the half of a long stroke: not covered enough
        val long = StrokeData("long", (0..40).map { k -> StrokePoint(10f + k, 40f) }, StrokeTool.PRESSURE_PEN, 0.5f, 0)
        controller.session.submit(AddElements(controller.document.pages[0].id, listOf(long)))
        assertFalse(controller.scribbleEraser.erase(scribble(9f, 37f, 15f), 0, StrokeTool.PRESSURE_PEN))
        assertEquals(5, controller.strokeIds().size)
    }

    @Test
    fun aHighlighterNeverErasesNorAReadOnlyDocumentNorTheSwitchOff() = runTest(UnconfinedTestDispatcher()) {
        val controller = controller(word("a", 10f, 10f, 4))
        assertFalse(controller.scribbleEraser.erase(scribble(9f, 10f, 17f), 0, StrokeTool.HIGHLIGHTER))
        controller.scribbleEraser.updateEnabled(false)
        assertFalse(controller.scribbleEraser.erase(scribble(9f, 10f, 17f), 0, StrokeTool.PRESSURE_PEN))
        assertFalse(controller.preferences.value.isScribbleEraseEnabled, "kept with the preferences")
        controller.scribbleEraser.updateEnabled(true)
        controller.session.isReadOnly = true
        assertFalse(controller.scribbleEraser.erase(scribble(9f, 10f, 17f), 0, StrokeTool.PRESSURE_PEN))
        assertEquals(4, controller.strokeIds().size)
    }
}
