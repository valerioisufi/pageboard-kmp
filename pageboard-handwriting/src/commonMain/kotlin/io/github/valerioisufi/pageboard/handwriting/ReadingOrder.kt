package io.github.valerioisufi.pageboard.handwriting

import io.github.valerioisufi.pageboard.model.geometry.Rect
import kotlin.math.max
import kotlin.math.min

/**
 * The order in which the blocks of a page are read (see `docs/plans/page-to-text.md`): by rows, top
 * to bottom, a row being the blocks that overlap vertically, left to right in a row; two columns of
 * the page (blocks side by side, each side as high as [COLUMN_SHARE] of the writing or more, their
 * blocks not lined up in rows with those of the other side) the left one first.
 */
public object ReadingOrder {
    /** How much of the height of the writing each side of a gutter covers, for the sides to be columns. */
    public const val COLUMN_SHARE: Float = 0.6f

    /** The share of the lower block two blocks overlap by, for them to be on one row. */
    public const val ROW_OVERLAP: Float = 0.5f

    /** The indexes of the blocks of [bounds] in reading order. */
    public fun of(bounds: List<Rect>): List<Int> = order(bounds.indices.toList(), bounds)

    private fun order(blocks: List<Int>, bounds: List<Rect>): List<Int> {
        if (blocks.size <= 1) return blocks
        columns(blocks, bounds)?.let { (left, right) -> return order(left, bounds) + order(right, bounds) }
        return rows(blocks, bounds)
    }

    /** The blocks split at the first gutter whose sides are both columns, `null` when there is none. */
    private fun columns(blocks: List<Int>, bounds: List<Rect>): Pair<List<Int>, List<Int>>? {
        val byLeft = blocks.sortedBy { bounds[it].left }
        val top = blocks.minOf { bounds[it].top }
        val height = blocks.maxOf { bounds[it].bottom } - top
        if (height <= 0f) return null
        var right = Float.NEGATIVE_INFINITY
        for (i in 0 until byLeft.lastIndex) {
            right = max(right, bounds[byLeft[i]].right)
            if (right >= bounds[byLeft[i + 1]].left) continue
            val left = byLeft.subList(0, i + 1)
            val rest = byLeft.subList(i + 1, byLeft.size)
            if (extent(left, bounds) < COLUMN_SHARE * height || extent(rest, bounds) < COLUMN_SHARE * height) continue
            // Blocks lined up across the gutter are rows (a term and its definition), not columns
            val (fewer, more) = if (left.size <= rest.size) left to rest else rest to left
            val lined = fewer.count { a -> more.any { b -> onOneRow(bounds[a], bounds[b]) } }
            if (lined * 2 < fewer.size) return left to rest
        }
        return null
    }

    private fun onOneRow(a: Rect, b: Rect): Boolean {
        val overlap = min(a.bottom, b.bottom) - max(a.top, b.top)
        return overlap >= ROW_OVERLAP * min(a.height, b.height).coerceAtLeast(MIN_HEIGHT_MM)
    }

    private fun extent(blocks: List<Int>, bounds: List<Rect>): Float = blocks.maxOf { bounds[it].bottom } - blocks.minOf { bounds[it].top }

    /** The blocks by rows, top to bottom, left to right in a row. */
    private fun rows(blocks: List<Int>, bounds: List<Rect>): List<Int> {
        val rows = mutableListOf<MutableList<Int>>()
        val bands = mutableListOf<Rect>()
        for (block in blocks.sortedBy { bounds[it].top }) {
            val b = bounds[block]
            val row = bands.indices.lastOrNull { r ->
                val overlap = min(bands[r].bottom, b.bottom) - max(bands[r].top, b.top)
                overlap >= ROW_OVERLAP * min(b.height, bands[r].height).coerceAtLeast(MIN_HEIGHT_MM)
            }
            if (row == null) {
                rows += mutableListOf(block)
                bands += b
            } else {
                rows[row] += block
                bands[row] = Rect(min(bands[row].left, b.left), min(bands[row].top, b.top), max(bands[row].right, b.right), max(bands[row].bottom, b.bottom))
            }
        }
        return rows.flatMap { row -> row.sortedBy { bounds[it].left } }
    }

    private const val MIN_HEIGHT_MM = 1f
}
