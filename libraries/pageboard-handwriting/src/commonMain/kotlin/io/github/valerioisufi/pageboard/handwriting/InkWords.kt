package io.github.valerioisufi.pageboard.handwriting

import io.github.valerioisufi.pageboard.model.geometry.Rect
import io.github.valerioisufi.pageboard.model.ink.unionOf

/**
 * The words of a line of handwriting told by the geometry of its strokes, for any reader (see
 * `docs/plans/handwriting-highlight.md`): the strokes that overlap horizontally are one group (a
 * letter of several strokes, the dot of an i, the bar of a t), and the spaces between the words are
 * the largest gaps between the groups, as many as the reading has spaces.
 */
public object InkWords {

    /**
     * How much larger than the largest gap left inside the words the smallest space between two
     * words must be, for the words to be told apart.
     */
    public const val SPACE_FACTOR: Float = 1.5f

    /**
     * The bounds of the [wordCount] words of [line], left to right: its strokes split at the
     * `wordCount - 1` largest gaps between their groups. `null` when the line has fewer groups than
     * words, or when those gaps do not stand out from the others (by [SPACE_FACTOR]).
     */
    public fun split(line: InkSample, wordCount: Int): List<Rect>? {
        val bounds = line.strokeBounds().filter { it.width > 0f || it.height > 0f }
        if (wordCount < 1 || bounds.isEmpty()) return null
        if (wordCount == 1) return listOf(unionOf(bounds))
        val groups = groupsOf(bounds)
        if (groups.size < wordCount) return null
        val gaps = (0 until groups.lastIndex).map { i -> i to (groups[i + 1].left - groups[i].right) }
        val sorted = gaps.sortedByDescending { it.second }
        val spaces = sorted.take(wordCount - 1)
        val smallestSpace = spaces.last().second
        val largestLeft = sorted.getOrNull(wordCount - 1)?.second ?: 0f
        if (smallestSpace <= 0f || smallestSpace < largestLeft * SPACE_FACTOR) return null
        val cuts = spaces.map { it.first }.sorted()
        val words = ArrayList<Rect>(wordCount)
        var from = 0
        for (cut in cuts + groups.lastIndex) {
            words += unionOf(groups.subList(from, cut + 1))
            from = cut + 1
        }
        return words
    }

    /** The groups of [bounds] that overlap horizontally, left to right, each its bounds. */
    private fun groupsOf(bounds: List<Rect>): List<Rect> {
        val groups = ArrayList<Rect>()
        for (rect in bounds.sortedBy { it.left }) {
            val last = groups.lastOrNull()
            if (last != null && rect.left <= last.right) {
                groups[groups.lastIndex] = Rect(last.left, minOf(last.top, rect.top), maxOf(last.right, rect.right), maxOf(last.bottom, rect.bottom))
            } else {
                groups += rect
            }
        }
        return groups
    }

    /**
     * The words of a line of a reading as [split] counts them: its parts between spaces, each with
     * its characters in [text] (the last one included).
     */
    public fun wordsOf(text: String): List<IntRange> = Regex("""\S+""").findAll(text).map { it.range }.toList()
}
