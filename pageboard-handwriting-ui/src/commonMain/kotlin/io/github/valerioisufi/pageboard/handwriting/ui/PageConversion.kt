package io.github.valerioisufi.pageboard.handwriting.ui

import io.github.valerioisufi.pageboard.canvas.port.EditorDocument
import io.github.valerioisufi.pageboard.handwriting.InkLines
import io.github.valerioisufi.pageboard.handwriting.InkReading
import io.github.valerioisufi.pageboard.handwriting.InkSample
import io.github.valerioisufi.pageboard.handwriting.ReadingOrder
import io.github.valerioisufi.pageboard.model.Document
import io.github.valerioisufi.pageboard.model.StrokeElement
import io.github.valerioisufi.pageboard.model.TextElement
import io.github.valerioisufi.pageboard.model.geometry.Rect
import io.github.valerioisufi.pageboard.model.ink.groupStrokes
import io.github.valerioisufi.pageboard.model.ink.isHandwriting
import io.github.valerioisufi.pageboard.model.ink.unionOf

/**
 * A block of handwriting of a page to convert (see [PageConversion]): its [strokes] of writing
 * (the drawing around them left out), what was read of them as text ([reading]) and as a formula
 * ([formula], when a reader of formulas is there), and the [kind] proposed.
 */
public class ConvertedBlock(
    public val strokes: List<StrokeElement>,
    public val reading: InkReading?,
    public val kind: Kind,
    public val formula: InkReading? = null
) {
    /** What a block becomes: a paragraph of text, a display formula, or ink as it is. */
    public enum class Kind { TEXT, FORMULA, INK }

    /** Where the block is on its page, in millimeters. */
    public val bounds: Rect? get() = InkSample.of(strokes).bounds
}

/**
 * A handwritten page converted into one text box (see `docs/plans/page-to-text.md`): the blocks of
 * its strokes of writing (`groupStrokes`) in reading order ([ReadingOrder]), each read with
 * [conversion]; then one text box with a paragraph a block made text and a display formula a block
 * made formula, in their order, in the place of their strokes, as one change to undo. Drawings,
 * blocks kept as ink and every other element stay where they are.
 */
public class PageConversion(
    public val conversion: HandwritingConversion,
    private val lines: InkLines = InkLines()
) {
    /** Whether the device reads the language of the notes now. */
    public suspend fun readsText(): Boolean = conversion.readsText()

    /** Whether the page at [pageIndex] of [document] has strokes of writing to convert. */
    public fun hasWriting(document: Document, pageIndex: Int): Boolean = writingOf(document, pageIndex).isNotEmpty()

    /** The blocks of the page at [pageIndex] of [document] in reading order, each read; [onBlock] told as each one is. */
    public suspend fun read(document: Document, pageIndex: Int, onBlock: (ConvertedBlock) -> Unit = {}): List<ConvertedBlock> {
        val writing = writingOf(document, pageIndex)
        if (writing.isEmpty()) return emptyList()
        val samples = writing.map { InkSample.of(listOf(it)) }
        val groups = groupStrokes(samples.map { it.bounds ?: Rect.Zero })
        val order = ReadingOrder.of(groups.map { group -> unionOf(group.mapNotNull { samples[it].bounds }) })
        val reading = conversion.reading
        return order.map { g ->
            val group = groups[g]
            // The strokes of its lines: what looks like a drawing stays ink
            val layout = lines.split(InkSample(group.flatMap { samples[it].strokes }))
            val lineStrokes = layout.lineStrokes.flatten().sorted().map { writing[group[it]] }
            val block = if (lineStrokes.isEmpty()) {
                ConvertedBlock(group.map { writing[it] }, null, ConvertedBlock.Kind.INK)
            } else {
                val text = conversion.read(lineStrokes)
                val formula = if (reading.readsFormulas) reading.readFormula(InkSample.of(lineStrokes)) else null
                val kind = when {
                    formula != null && looksLikeFormula(formula.text) -> ConvertedBlock.Kind.FORMULA
                    text != null -> ConvertedBlock.Kind.TEXT
                    else -> ConvertedBlock.Kind.INK
                }
                ConvertedBlock(lineStrokes, text, kind, formula)
            }
            onBlock(block)
            block
        }
    }

    /**
     * The text of [blocks] made text or formula, in their order: [texts] (one for each block, its
     * text or the LaTeX of its formula) as paragraphs, a formula as `$$…$$` on its own line.
     */
    public fun textOf(blocks: List<ConvertedBlock>, texts: List<String>): String =
        blocks.indices.mapNotNull { i ->
            val text = texts.getOrNull(i)?.trim().orEmpty()
            when {
                text.isEmpty() -> null
                blocks[i].kind == ConvertedBlock.Kind.TEXT -> text
                blocks[i].kind == ConvertedBlock.Kind.FORMULA -> "$$" + text + "$$"
                else -> null
            }
        }.joinToString("\n\n")

    /**
     * Replaces the strokes of the [blocks] made text or formula (with a text in [texts]) with one
     * text box holding them in their order, at the top left of those strokes, as wide as they are and
     * [MIN_WIDTH_SHARE] of the page at least, in one change; the text box, or `null` when nothing is
     * converted or the document may not change.
     */
    public fun replace(document: EditorDocument, pageId: String, blocks: List<ConvertedBlock>, texts: List<String>): TextElement? {
        val page = document.document.pages.firstOrNull { it.id == pageId } ?: return null
        val converted = blocks.indices.filter { i ->
            blocks[i].kind != ConvertedBlock.Kind.INK && texts.getOrNull(i)?.isNotBlank() == true
        }
        if (converted.isEmpty()) return null
        val text = textOf(blocks, texts)
        val strokes = converted.flatMap { blocks[it].strokes }
        val box = conversion.textBox(strokes, text)
        val width = maxOf(box.width, MIN_WIDTH_SHARE * page.widthMm).coerceAtMost(page.widthMm - box.x - MARGIN_MM).coerceAtLeast(box.width)
        box.width = width
        return conversion.replace(document, pageId, strokes, box)
    }

    private fun writingOf(document: Document, pageIndex: Int): List<StrokeElement> =
        document.pages.getOrNull(pageIndex)?.strokes?.filter { it.brushConfig.tool.isHandwriting && it.mesh.points.isNotEmpty() }.orEmpty()

    public companion object {
        /** The width of the text box at least, as a share of the width of the page. */
        public const val MIN_WIDTH_SHARE: Float = 0.6f

        /** The room left at the right of the page (millimeters). */
        private const val MARGIN_MM = 5f

        /** Whether a reading of a formula has the operators or the levels of one, not a word only. */
        internal fun looksLikeFormula(latex: String): Boolean =
            latex.any { it in "=+^_<>/" } || Regex("""\\[a-zA-Z]+""").containsMatchIn(latex)
    }
}
