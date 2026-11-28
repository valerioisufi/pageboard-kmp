package io.github.valerioisufi.pageboard.handwriting

import io.github.valerioisufi.pageboard.model.geometry.Rect
import kotlin.test.Test
import kotlin.test.assertEquals

/** The order the blocks of a page are read in (see `docs/plans/page-to-text.md`). */
class ReadingOrderTest {

    private fun block(left: Float, top: Float, width: Float = 40f, height: Float = 8f) = Rect(left, top, left + width, top + height)

    @Test
    fun rowsTopToBottomAndLeftToRightInARow() {
        val blocks = listOf(
            block(10f, 50f), // 0: second row, left
            block(120f, 12f), // 1: first row, right (a little lower than the left one)
            block(10f, 10f), // 2: first row, left
            block(120f, 49f) // 3: second row, right
        )
        assertEquals(listOf(2, 1, 0, 3), ReadingOrder.of(blocks))
    }

    @Test
    fun twoColumnsTheLeftOneFirst() {
        // Two columns of three paragraphs each, not lined up, the gutter between 50 and 110 mm
        val left = listOf(block(10f, 10f, height = 30f), block(10f, 55f, height = 20f), block(10f, 95f, height = 40f))
        val right = listOf(block(110f, 30f, height = 10f), block(110f, 70f, height = 18f), block(110f, 140f, height = 10f))
        val blocks = listOf(right[0], left[1], right[2], left[0], right[1], left[2])
        assertEquals(listOf(3, 1, 5, 0, 4, 2), ReadingOrder.of(blocks))
    }

    @Test
    fun blocksLinedUpAcrossTheGutterAreRows() {
        // A term and its definition, three times
        val blocks = listOf(block(10f, 10f), block(110f, 10f), block(10f, 40f), block(110f, 41f), block(10f, 70f), block(110f, 69f))
        assertEquals(listOf(0, 1, 2, 3, 4, 5), ReadingOrder.of(blocks))
    }

    @Test
    fun aBlockAcrossTheColumnsMakesRows() {
        // A title across the page: no gutter, rows
        val blocks = listOf(block(10f, 60f), block(110f, 60f), block(10f, 10f, width = 160f))
        assertEquals(listOf(2, 0, 1), ReadingOrder.of(blocks))
    }

    @Test
    fun aShortSideIsNotAColumn() {
        // A date in a corner beside a page of lines: rows, the date with the first line
        val blocks = listOf(block(10f, 10f), block(10f, 40f), block(10f, 70f), block(150f, 10f, width = 20f))
        assertEquals(listOf(0, 3, 1, 2), ReadingOrder.of(blocks))
    }

    @Test
    fun noneOrOne() {
        assertEquals(emptyList(), ReadingOrder.of(emptyList()))
        assertEquals(listOf(0), ReadingOrder.of(listOf(block(0f, 0f))))
    }
}
