package io.github.valerioisufi.pageboard.handwriting.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.valerioisufi.pageboard.canvas.port.EditorDocument
import io.github.valerioisufi.pageboard.handwriting.InkLines
import io.github.valerioisufi.pageboard.handwriting.InkReading
import io.github.valerioisufi.pageboard.handwriting.InkSample
import io.github.valerioisufi.pageboard.model.StrokeElement
import io.github.valerioisufi.pageboard.model.TextElement
import io.github.valerioisufi.pageboard.model.change.AddElements
import io.github.valerioisufi.pageboard.model.change.ChangeObserver
import io.github.valerioisufi.pageboard.model.change.ChangeOrigin
import io.github.valerioisufi.pageboard.model.change.CommittedChange
import io.github.valerioisufi.pageboard.model.change.CompositeChange
import io.github.valerioisufi.pageboard.model.change.DocumentChange
import io.github.valerioisufi.pageboard.model.change.StrokeData
import io.github.valerioisufi.pageboard.model.geometry.Rect
import io.github.valerioisufi.pageboard.model.ink.groupStrokes
import io.github.valerioisufi.pageboard.model.ink.isHandwriting
import io.github.valerioisufi.pageboard.model.ink.unionOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * The handwriting read while writing (see `docs/plans/live-handwriting.md`): when the user stops
 * writing for [pauseMs], the line they wrote last (the line, by [lines], of the block of the last
 * stroke) is read once with [conversion], and offered as [suggestion]; nothing changes unless it is
 * [accept]ed, which converts the line as "Convert to text" does (one change to undo).
 *
 * Only the strokes written here are read: the changes of another device, undo and redo are not.
 * The suggestion goes when writing goes on, after [SHOWN_MS], or when [dismiss]ed.
 */
public class LiveReading(
    private val conversion: HandwritingConversion,
    private val isEnabled: () -> Boolean,
    private val lines: InkLines = InkLines(),
    private val pauseMs: Long = PAUSE_MS
) {
    /** The line read, on the page [pageId] (at [pageIndex]): its [strokes], their [bounds] in page millimeters, its [reading]. */
    public class Suggestion internal constructor(
        public val pageIndex: Int,
        public val pageId: String,
        public val strokes: List<StrokeElement>,
        public val reading: InkReading,
        public val bounds: Rect
    )

    /** The line read and offered now, `null` for none. */
    public var suggestion: Suggestion? by mutableStateOf(null)
        private set

    private var document: EditorDocument? = null
    private var scope: CoroutineScope? = null
    private var job: Job? = null
    private val observer = ChangeObserver(::onChange)

    /** Follows the changes of [document], reading in [scope]: until [detach]. */
    public fun attach(document: EditorDocument, scope: CoroutineScope) {
        detach()
        this.document = document
        this.scope = scope
        document.addObserver(observer)
    }

    /** Stops following the document; the suggestion goes. */
    public fun detach() {
        document?.removeObserver(observer)
        document = null
        scope = null
        dismiss()
    }

    /** Takes the suggestion away, and gives up a reading going on. */
    public fun dismiss() {
        job?.cancel()
        job = null
        suggestion = null
    }

    /**
     * Converts the line offered into a text box holding [text] (its reading, or one of the others),
     * in one change; the text box, or `null` when the strokes are gone or the document may not change.
     */
    public fun accept(text: String = suggestion?.reading?.text.orEmpty()): TextElement? {
        val offered = suggestion ?: return null
        val target = document ?: return null
        dismiss()
        val page = target.document.pages.firstOrNull { it.id == offered.pageId } ?: return null
        val ids = offered.strokes.map { it.id }.toSet()
        val strokes = page.strokes.filter { it.id in ids }
        if (strokes.size != ids.size || text.isBlank()) return null
        return conversion.replace(target, page.id, strokes, conversion.textBox(strokes, text.trim()))
    }

    private fun onChange(committed: CommittedChange) {
        val added = if (committed.origin == ChangeOrigin.LOCAL) strokesAdded(committed.change) else emptyList()
        // Anything else (writing elsewhere, an undo, a change of another device) takes it away
        dismiss()
        val (pageId, lastId) = added.lastOrNull() ?: return
        if (!isEnabled()) return
        val launcher = scope ?: return
        job = launcher.launch {
            delay(pauseMs)
            val offered = readLine(pageId, lastId) ?: return@launch
            suggestion = offered
            delay(SHOWN_MS)
            if (suggestion === offered) suggestion = null
        }
    }

    /** The line of the block of the stroke [lastId] of the page [pageId], read; `null` when nothing is read. */
    private suspend fun readLine(pageId: String, lastId: String): Suggestion? {
        val target = document ?: return null
        val pages = target.document.pages
        val pageIndex = pages.indexOfFirst { it.id == pageId }.takeIf { it >= 0 } ?: return null
        val writing = pages[pageIndex].strokes.filter { it.brushConfig.tool.isHandwriting && it.mesh.points.isNotEmpty() }
        val last = writing.indexOfFirst { it.id == lastId }.takeIf { it >= 0 } ?: return null
        val samples = writing.map { InkSample.of(listOf(it)) }
        val block = groupStrokes(samples.map { it.bounds ?: Rect.Zero }).firstOrNull { last in it } ?: return null
        val layout = lines.split(InkSample(block.flatMap { samples[it].strokes }))
        val line = layout.lineStrokes.firstOrNull { indexes -> indexes.any { block[it] == last } } ?: return null
        val strokes = line.map { writing[block[it]] }
        val reading = conversion.read(strokes)?.takeIf { it.text.isNotBlank() } ?: return null
        val bounds = unionOf(line.mapNotNull { samples[block[it]].bounds })
        return Suggestion(pageIndex, pageId, strokes, reading, bounds)
    }

    public companion object {
        /** How long the user stops writing before the line is read (milliseconds). */
        public const val PAUSE_MS: Long = 800

        /** How long a suggestion stays when nothing happens (milliseconds). */
        public const val SHOWN_MS: Long = 8_000

        /** The strokes of writing [change] adds, each with its page, in their order. */
        internal fun strokesAdded(change: DocumentChange): List<Pair<String, String>> = when (change) {
            is AddElements -> change.elements.filterIsInstance<StrokeData>().filter { it.tool.isHandwriting }.map { change.pageId to it.id }
            is CompositeChange -> change.changes.flatMap(::strokesAdded)
            else -> emptyList()
        }
    }
}
