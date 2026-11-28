package io.github.valerioisufi.pageboard.handwriting.ui

import io.github.valerioisufi.pageboard.canvas.controller.DocumentFind
import io.github.valerioisufi.pageboard.canvas.controller.FindSource
import io.github.valerioisufi.pageboard.handwriting.InkLines
import io.github.valerioisufi.pageboard.handwriting.InkReading
import io.github.valerioisufi.pageboard.handwriting.InkSample
import io.github.valerioisufi.pageboard.handwriting.InkWords
import io.github.valerioisufi.pageboard.model.ink.unionOf
import io.github.valerioisufi.pageboard.model.Document
import io.github.valerioisufi.pageboard.model.Page
import io.github.valerioisufi.pageboard.model.geometry.Rect
import io.github.valerioisufi.pageboard.model.ink.blockKey
import io.github.valerioisufi.pageboard.model.ink.groupStrokes
import io.github.valerioisufi.pageboard.model.ink.isHandwriting

/**
 * The places of the handwriting of a page for the search of the document (see
 * `docs/plans/find-replace.md`): the strokes of writing of the page grouped in blocks as the search
 * of the library groups them (`groupStrokes`, `blockKey`), the reading of each block taken from
 * [readings] (by key of block: nothing is read here, a block not read yet is not found), the text
 * looked for found in its most likely reading, then in its other readings.
 *
 * A place in the most likely reading is marked on its words ([InkWords]), else on its line, when
 * the lines of the reading are as many as those [lines] splits the block into, else on the whole
 * block (see `docs/plans/handwriting-highlight.md`); a place among the other readings
 * only ([DocumentFind.Match.isCandidate]) on the whole block, once a block.
 */
public class HandwritingFindSource(
    private val readings: suspend (documentId: String) -> Map<String, InkReading>,
    private val lines: InkLines = InkLines()
) : FindSource {

    override suspend fun matches(document: Document, page: Page, pageIndex: Int, query: String): List<DocumentFind.Match> {
        if (query.isEmpty()) return emptyList()
        val writing = page.strokes.filter { it.brushConfig.tool.isHandwriting && it.mesh.points.isNotEmpty() }
        if (writing.isEmpty()) return emptyList()
        val read = readings(document.id)
        if (read.isEmpty()) return emptyList()
        val samples = writing.map { InkSample.of(listOf(it)) }
        val bounds = samples.map { it.bounds ?: Rect.Zero }
        val found = ArrayList<DocumentFind.Match>()
        for (group in groupStrokes(bounds)) {
            val key = blockKey(group.map { writing[it].id })
            val reading = read[key] ?: continue
            val block = InkSample(group.flatMap { samples[it].strokes })
            val blockBounds = block.bounds ?: continue
            val text = reading.text
            val places = FindSource.occurrences(FindSource.fold(text), query)
            if (places.isNotEmpty()) {
                val blockLines = linesOf(block, text)
                for ((start, end) in places) {
                    val line = text.substring(0, start).count { it == '\n' }
                    val rect = blockLines?.getOrNull(line)?.let { sample -> wordsAt(sample, text, start, end) ?: sample.bounds } ?: blockBounds
                    found += DocumentFind.Match(
                        page.id, pageIndex, key, DocumentFind.Source.HANDWRITING, start, end, listOf(rect),
                        context = DocumentFind.Context.of(text, start, end)
                    )
                }
                continue
            }
            // Among the other readings only: maybe
            val other = FindSource.occurrences(FindSource.fold(reading.searchText), query).firstOrNull() ?: continue
            found += DocumentFind.Match(
                page.id, pageIndex, key, DocumentFind.Source.HANDWRITING, other.first, other.second, listOf(blockBounds),
                context = DocumentFind.Context.of(reading.searchText, other.first, other.second),
                isCandidate = true
            )
        }
        return found
    }

    /** The lines of [block], one for each line of [text], `null` when they are not as many. */
    private fun linesOf(block: InkSample, text: String): List<InkSample>? {
        val split = lines.split(block).lines
        val count = text.count { it == '\n' } + 1
        return split.takeIf { it.size == count }
    }

    /**
     * The bounds of the words of [line] holding the characters from [start] to [end] (exclusive) of
     * [text] (see [InkWords]), `null` when the words of the line cannot be told.
     */
    private fun wordsAt(line: InkSample, text: String, start: Int, end: Int): Rect? {
        val lineStart = text.lastIndexOf('\n', start - 1) + 1
        val lineEnd = text.indexOf('\n', start).let { if (it < 0) text.length else it }
        val words = InkWords.wordsOf(text.substring(lineStart, lineEnd))
        val rects = InkWords.split(line, words.size) ?: return null
        val first = words.indexOfFirst { start - lineStart <= it.last }.takeIf { it >= 0 } ?: return null
        val last = words.indexOfLast { end - 1 - lineStart >= it.first }.takeIf { it >= first } ?: return null
        return unionOf(rects.subList(first, last + 1))
    }
}
