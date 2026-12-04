package io.github.valerioisufi.pageboard.handwriting

import io.github.valerioisufi.pageboard.model.StrokePoint
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** The words of a line of handwriting told by its gaps (see `docs/plans/handwriting-highlight.md`). */
class InkWordsTest {

    /** A letter 2.4 mm wide and 5 mm high at [x]: a zigzag. */
    private fun letter(x: Float, y: Float = 10f) = (0..6).map { k -> StrokePoint(x + k * 0.4f, y + if (k % 2 == 0) 0f else 5f) }

    /** A word of [letters] letters from [x], a letter every 4 mm (gaps of 1.6 mm). */
    private fun word(x: Float, letters: Int) = (0 until letters).map { letter(x + it * 4f) }

    @Test
    fun theWordsAreSplitAtTheLargestGaps() {
        // "ciao" (16 mm), a space of 8 mm, "mondo"
        val line = InkSample(word(10f, 4) + word(32f, 5))
        val words = assertNotNull(InkWords.split(line, 2))
        assertEquals(2, words.size)
        assertEquals(10f, words[0].left, 0.01f)
        assertEquals(24.4f, words[0].right, 0.01f)
        assertEquals(32f, words[1].left, 0.01f)
        assertEquals(50.4f, words[1].right, 0.01f)
    }

    @Test
    fun aDottedIAndACrossedTAreOneWord() {
        // "it" then "ok": the dot over the i and the bar across the t overlap their stems
        val i = listOf(listOf(StrokePoint(10f, 11f), StrokePoint(10.2f, 15f)), listOf(StrokePoint(10f, 8f), StrokePoint(10.3f, 8.2f)))
        val t = listOf(listOf(StrokePoint(13f, 9f), StrokePoint(13.2f, 15f)), listOf(StrokePoint(11.5f, 11f), StrokePoint(14.5f, 11f)))
        val ok = word(24f, 2)
        val words = assertNotNull(InkWords.split(InkSample(i + t + ok), 2))
        assertEquals(10f, words[0].left, 0.01f)
        assertEquals(14.5f, words[0].right, 0.01f)
        assertEquals(24f, words[1].left, 0.01f)
    }

    @Test
    fun fewerGroupsThanWordsCannotBeTold() {
        assertNull(InkWords.split(InkSample(word(10f, 2)), 3))
    }

    @Test
    fun gapsThatDoNotStandOutCannotBeTold() {
        // Every letter 4 mm from the next: no space larger than the others
        assertNull(InkWords.split(InkSample(word(10f, 6)), 2))
    }

    @Test
    fun oneWordIsTheWholeLine() {
        val words = assertNotNull(InkWords.split(InkSample(word(10f, 3)), 1))
        assertEquals(10f, words.single().left, 0.01f)
        assertEquals(20.4f, words.single().right, 0.01f)
    }

    @Test
    fun theWordsOfAReadingAreItsPartsBetweenSpaces() {
        assertEquals(listOf(0..3, 6..10, 12..18), InkWords.wordsOf("ciao  mondo l'altro"))
    }
}
