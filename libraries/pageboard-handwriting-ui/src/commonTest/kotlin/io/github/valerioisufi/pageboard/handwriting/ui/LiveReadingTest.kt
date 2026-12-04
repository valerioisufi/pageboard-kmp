package io.github.valerioisufi.pageboard.handwriting.ui

import io.github.valerioisufi.pageboard.canvas.controller.PageboardController
import io.github.valerioisufi.pageboard.handwriting.HandwritingEngines
import io.github.valerioisufi.pageboard.handwriting.HandwritingReading
import io.github.valerioisufi.pageboard.handwriting.InkReading
import io.github.valerioisufi.pageboard.handwriting.InkSample
import io.github.valerioisufi.pageboard.handwriting.TextInkRecognizer
import io.github.valerioisufi.pageboard.model.Document
import io.github.valerioisufi.pageboard.model.StrokePoint
import io.github.valerioisufi.pageboard.model.StrokeTool
import io.github.valerioisufi.pageboard.model.change.AddElements
import io.github.valerioisufi.pageboard.model.change.StrokeData
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/** The line just written read while writing (see `docs/plans/live-handwriting.md`). */
class LiveReadingTest {
    /** Reads every line as "riga N" (N its strokes), "riga" among the other readings. */
    private class Reader : TextInkRecognizer {
        var reads = 0
        override val version = "fake"
        override suspend fun languages() = setOf("it")
        override suspend fun recognize(ink: InkSample, language: String, context: String): InkReading {
            reads++
            return InkReading("riga ${ink.strokes.size}", listOf("riga"))
        }
    }

    /** A word of [letters] letters 5 mm high at ([x], [y]). */
    private fun word(name: String, x: Float, y: Float, letters: Int) = (0 until letters).map { i ->
        StrokeData("$name$i", (0..6).map { k -> StrokePoint(x + i * 4f + k * 0.4f, y + if (k % 2 == 0) 0f else 5f) }, StrokeTool.PRESSURE_PEN, 0.5f, 0)
    }

    private class Scene(val controller: PageboardController, val reader: Reader, val live: LiveReading) {
        val pageId: String get() = controller.document.pages[0].id

        fun write(strokes: List<StrokeData>) {
            controller.session.submit(AddElements(pageId, strokes))
        }
    }

    private fun TestScope.scene(enabled: () -> Boolean = { true }): Scene {
        val controller = PageboardController(document = Document(), coroutineScope = backgroundScope)
        val reader = Reader()
        val conversion = HandwritingConversion(HandwritingReading(HandwritingEngines(listOf(reader)))) { "it" }
        val live = LiveReading(conversion, enabled)
        live.attach(controller.ports.document, backgroundScope)
        return Scene(controller, reader, live)
    }

    private fun TestScope.pause(ms: Long = LiveReading.PAUSE_MS + 10) {
        advanceTimeBy(ms)
        runCurrent()
    }

    @Test
    fun theLastLineIsReadOnceAfterThePause() = runTest {
        val scene = scene()
        // Two lines of a block, the second written last
        scene.write(word("a", 10f, 10f, 4))
        scene.write(word("b", 10f, 20f, 3))
        assertNull(scene.live.suggestion, "not before the pause")
        pause()
        val offered = assertNotNull(scene.live.suggestion)
        assertEquals("riga 3", offered.reading.text, "the line of the last stroke")
        assertEquals(setOf("b0", "b1", "b2"), offered.strokes.map { it.id }.toSet())
        assertEquals(1, scene.reader.reads)
        pause(LiveReading.SHOWN_MS)
        assertNull(scene.live.suggestion, "gone after a while")
        assertEquals(1, scene.reader.reads, "read once")
    }

    @Test
    fun writingAgainBeforeThePauseWaitsForTheNext() = runTest {
        val scene = scene()
        scene.write(word("a", 10f, 10f, 2))
        pause(500)
        scene.write(word("c", 18f, 10f, 2))
        pause(500)
        assertNull(scene.live.suggestion)
        assertEquals(0, scene.reader.reads)
        pause(400)
        assertEquals("riga 4", scene.live.suggestion?.reading?.text)
    }

    @Test
    fun anUndoIsNotReadAndTakesTheSuggestionAway() = runTest {
        val scene = scene()
        scene.write(word("a", 10f, 10f, 4))
        pause()
        assertNotNull(scene.live.suggestion)
        scene.controller.undo()
        assertNull(scene.live.suggestion)
        pause()
        assertNull(scene.live.suggestion, "the undo is not read")
        assertEquals(1, scene.reader.reads)
    }

    @Test
    fun aTapConvertsTheLineInOneChange() = runTest {
        val scene = scene()
        scene.write(word("a", 10f, 10f, 4))
        pause()
        val box = assertNotNull(scene.live.accept("ciao"))
        val page = scene.controller.document.pages[0]
        assertTrue(page.strokes.isEmpty())
        assertEquals(listOf("ciao"), page.texts.map { it.text })
        assertEquals(box.id, page.texts.single().id)
        assertNull(scene.live.suggestion)
        scene.controller.undo()
        assertEquals(4, scene.controller.document.pages[0].strokes.size, "one undo")
    }

    @Test
    fun turnedOffNothingIsRead() = runTest {
        val scene = scene(enabled = { false })
        scene.write(word("a", 10f, 10f, 4))
        pause()
        assertNull(scene.live.suggestion)
        assertEquals(0, scene.reader.reads)
    }
}
