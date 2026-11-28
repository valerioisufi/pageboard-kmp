package io.github.valerioisufi.pageboard.canvas.controller

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.valerioisufi.pageboard.canvas.render.tile.TextBlockLayout
import io.github.valerioisufi.pageboard.canvas.render.tile.TextTileAdapter
import io.github.valerioisufi.pageboard.model.Page
import io.github.valerioisufi.pageboard.model.TextElement
import io.github.valerioisufi.pageboard.model.PdfTextLayout
import io.github.valerioisufi.pageboard.model.geometry.Matrix2D
import io.github.valerioisufi.pageboard.model.geometry.Rect
import io.github.valerioisufi.pageboard.model.pdfPointsToPageMm
import io.github.valerioisufi.pageboard.model.change.ChangeObserver
import io.github.valerioisufi.pageboard.model.change.UpdateTexts
import io.github.valerioisufi.pageboard.model.change.toData
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield

/**
 * Finding a text in the document open (see `docs/plans/find-in-document.md`): the words of its texts as
 * they are shown (the notation of Markdown hidden, as the adapter of the texts lays them out) and
 * the text of its PDF pages, without telling capitals and accents apart. The places found are
 * drawn on the pages (see `FindOverlay`), the current one shown on screen.
 *
 * The search runs on the thread of the controller, a page at a time; a new query, or [refresh]
 * after a change of the document, starts it again.
 */
public class DocumentFind internal constructor(private val controller: PageboardController) {

    /**
     * What a place found is in: the words of a text, the source of a formula of a text, the text of
     * a PDF page, the handwriting read, or what another [FindSource] finds.
     */
    public enum class Source { TEXT, FORMULA, PDF, HANDWRITING, OTHER }

    /**
     * The words around a place found, to show it in a list: [before] it, the place itself ([text]),
     * and [after] it, each as shown, cut to a few words.
     */
    public class Context(public val before: String, public val text: String, public val after: String) {
        public companion object {
            /** No context. */
            public val NONE: Context = Context("", "", "")

            /** The context of the characters from [start] to [end] of [text], [around] characters each side at most. */
            public fun of(text: String, start: Int, end: Int, around: Int = CONTEXT_CHARS): Context {
                var from = (start - around).coerceAtLeast(0)
                var to = (end + around).coerceAtMost(text.length)
                // Whole words where the text goes on
                if (from > 0) text.indexOf(' ', from).takeIf { it in from until start }?.let { from = it + 1 }
                if (to < text.length) text.lastIndexOf(' ', to).takeIf { it >= end }?.let { to = it }
                fun clean(part: String) = part.replace(Regex("""\s+"""), " ")
                return Context(
                    (if (from > 0) "…" else "") + clean(text.substring(from, start)),
                    clean(text.substring(start, end)),
                    clean(text.substring(end, to)) + (if (to < text.length) "…" else "")
                )
            }
        }
    }

    /**
     * A place found: on the page [pageId] (at [pageIndex] when it was found), in the element
     * [elementId] (a text, a PDF page, the key of a block of handwriting: [source]), from the
     * character [start] to [end] of what that element shows; its [rects] in millimeters of the page,
     * a line each.
     *
     * @property sourceRange the characters of the source of the text (the last one included) that
     *   replacing this place changes, `null` when it cannot be replaced (a PDF, the handwriting, a
     *   place across the notation of the text).
     * @property context the words around it.
     * @property isCandidate found among the other readings of the handwriting only, not in the
     *   most likely one.
     */
    public class Match(
        public val pageId: String,
        public val pageIndex: Int,
        public val elementId: String,
        public val source: Source,
        public val start: Int,
        public val end: Int,
        public val rects: List<Rect>,
        public val sourceRange: IntRange? = null,
        public val context: Context = Context.NONE,
        public val isCandidate: Boolean = false
    ) {
        /** The rectangle around every line of the place. */
        public val bounds: Rect
            get() = Rect(rects.minOf { it.left }, rects.minOf { it.top }, rects.maxOf { it.right }, rects.maxOf { it.bottom })

        /** Whether replacing it changes the text it is in. */
        public val isReplaceable: Boolean get() = sourceRange != null
    }

    /**
     * The sources of places the editor cannot find itself (e.g. the handwriting), given by the
     * extensions: their places follow those of the texts and the PDF of each page.
     */
    public var sources: List<FindSource> = emptyList()

    /** Whether the bar of the search is open. */
    public var isOpen: Boolean by mutableStateOf(false)
        private set

    /** Whether the field of the replacement shows under the one of the search (see [replace]). */
    public var isReplaceShown: Boolean by mutableStateOf(false)
        private set

    /** Shows or hides the field of the replacement, never in a document that may only be read. */
    public fun showReplace(shown: Boolean) {
        isReplaceShown = shown && canReplace
    }

    /** What is looked for. */
    public var query: String by mutableStateOf("")
        private set

    /** The places found so far, in the order of the pages, then of the elements, then of the text. */
    public var matches: List<Match> by mutableStateOf(emptyList())
        private set

    /** The index in [matches] of the place shown, -1 for none. */
    public var current: Int by mutableIntStateOf(-1)
        private set

    /** Whether the pages are still being read. */
    public var isSearching: Boolean by mutableStateOf(false)
        private set

    private var job: Job? = null
    private var pending: Job? = null

    /** A change of the document while the bar is open: the places looked for again, the view kept. */
    private val observer: ChangeObserver = ChangeObserver {
        if (!isOpen || query.isBlank()) return@ChangeObserver
        pending?.cancel()
        pending = controller.coroutineScope.launch {
            delay(REFRESH_DELAY_MS)
            refresh(jump = false)
        }
    }

    /** Opens the bar of the search, with what it held last. */
    public fun open() {
        if (!isOpen) controller.session.addObserver(observer)
        isOpen = true
        if (query.isNotEmpty()) refresh()
    }

    /** Closes the bar and takes the places found off the pages. */
    public fun close() {
        if (isOpen) controller.session.removeObserver(observer)
        isOpen = false
        pending?.cancel()
        job?.cancel()
        matches = emptyList()
        current = -1
        isSearching = false
        controller.requestRedraw()
    }

    /** Looks for [text] (empty: nothing), the first place found at or after the page on screen shown. */
    public fun search(text: String) {
        query = text
        refresh()
    }

    /**
     * Looks for [query] again: the first place at or after the page on screen shown when [jump];
     * else (the document changed) the place shown before kept, the view where it is.
     */
    public fun refresh(jump: Boolean = true) {
        refresh(jump, choose = null)
    }

    /**
     * [refresh], the place shown after it the first one [resumeAt] takes (going round to the first
     * one), shown on screen.
     */
    private fun refresh(jump: Boolean, resumeAt: (Match) -> Boolean) {
        refresh(jump, choose = { found -> found.indexOfFirst(resumeAt).takeIf { it >= 0 } ?: 0 })
    }

    /**
     * Opens the bar on [text] (see `docs/plans/handwriting-highlight.md`): the place shown the one
     * of the page [pageId] nearest to [near] (its center), else the first one; when nothing is found
     * the bar closes again if [closeIfNone], so a note opened for something it does not hold
     * literally (found by its meaning) opens as before.
     */
    public fun openWith(text: String, pageId: String? = null, near: Rect? = null, closeIfNone: Boolean = true) {
        if (!isOpen) controller.session.addObserver(observer)
        isOpen = true
        query = text
        refresh(jump = false, choose = { found ->
            val onPage = found.withIndex().filter { it.value.pageId == pageId }
            if (onPage.isEmpty() || near == null) {
                onPage.firstOrNull()?.index ?: 0
            } else {
                onPage.minBy { (_, match) -> distance(match.bounds, near) }.index
            }
        }, onNone = { if (closeIfNone) close() })
    }

    private fun distance(a: Rect, b: Rect): Float {
        val dx = (a.left + a.right) / 2f - (b.left + b.right) / 2f
        val dy = (a.top + a.bottom) / 2f - (b.top + b.bottom) / 2f
        return dx * dx + dy * dy
    }

    /**
     * [refresh], the place shown after it the one [choose] picks among those found, shown on screen,
     * when [choose] is given; [onNone] called when nothing is found.
     */
    private fun refresh(jump: Boolean, choose: ((List<Match>) -> Int)?, onNone: () -> Unit = {}) {
        job?.cancel()
        val wanted = fold(query.trim())
        val before = matches.getOrNull(current)
        if (jump) matches = emptyList()
        current = -1
        if (wanted.isEmpty()) {
            isSearching = false
            controller.requestRedraw()
            onNone()
            return
        }
        isSearching = true
        val from = controller.viewport.mostVisiblePageIndex() ?: 0
        job = controller.coroutineScope.launch {
            val found = ArrayList<Match>()
            val pages = controller.document.pages.toList()
            for ((index, page) in pages.withIndex()) {
                found += matchesOn(page, index, wanted)
                // The first place after the page on screen as soon as it is found
                if (jump && current < 0 && index >= from && found.isNotEmpty()) {
                    matches = found.toList()
                    show(found.indexOfFirst { it.pageIndex >= from }.takeIf { it >= 0 } ?: 0)
                }
                yield()
            }
            matches = found
            if (choose != null) {
                if (found.isNotEmpty()) show(choose(found).coerceIn(found.indices))
            } else if (!jump) {
                // The same place, or the first one after where it was
                current = if (before == null || found.isEmpty()) -1 else found.indexOfFirst {
                    it.pageIndex > before.pageIndex || (it.pageIndex == before.pageIndex && (it.elementId != before.elementId || it.start >= before.start))
                }.takeIf { it >= 0 } ?: found.lastIndex
            } else if (current < 0 && found.isNotEmpty()) {
                show(0)
            }
            if (current >= found.size) current = found.lastIndex
            isSearching = false
            controller.requestRedraw()
            if (found.isEmpty()) onNone()
        }
    }

    /** Whether the places found may be replaced: the document may be changed. */
    public val canReplace: Boolean get() = !controller.isReadOnly

    /**
     * Replaces the place shown with [replacement] (written as typed: Markdown, as a text box takes
     * it) and shows the next one; a place that cannot be replaced (see [Match.isReplaceable]) is
     * left as it is and the next one shown. A text being written is finished first.
     */
    public fun replace(replacement: String) {
        if (!canReplace) return
        val shown = matches.getOrNull(current) ?: return
        if (!shown.isReplaceable) {
            next()
            return
        }
        finishWriting()
        val wanted = fold(query.trim())
        // Found again in its text as it is now, which finishing the writing may have changed
        val page = controller.document.pages.firstOrNull { it.id == shown.pageId } ?: return
        val index = controller.document.pages.indexOf(page)
        val match = textMatchesOn(page, index, wanted).firstOrNull {
            it.elementId == shown.elementId && it.source == shown.source && it.start == shown.start && it.isReplaceable
        } ?: return refresh(jump = false)
        if (submitReplacements(listOf(match), replacement) == 0) return
        val range = match.sourceRange!!
        // The next place: after the replacement in its text, else after its text
        val resumeFrom = range.first + replacement.length
        refresh(jump = false) {
            it.pageIndex > index || (it.pageIndex == index && it.elementId != match.elementId && afterInPage(page, match.elementId, it.elementId)) ||
                (it.elementId == match.elementId && (it.sourceRange?.first ?: -1) >= resumeFrom)
        }
    }

    /**
     * Replaces every place that can be replaced with [replacement], in one change to undo; how many
     * were replaced. The places that cannot be (see [Match.isReplaceable]) are left as they are.
     */
    public fun replaceAll(replacement: String): Int {
        if (!canReplace) return 0
        val wanted = fold(query.trim())
        if (wanted.isEmpty()) return 0
        finishWriting()
        val all = controller.document.pages.withIndex().flatMap { (index, page) -> textMatchesOn(page, index, wanted) }
        val replaced = controller.ports.document.group { submitReplacements(all, replacement) }
        if (replaced > 0) refresh(jump = false)
        return replaced
    }

    /** Whether the element [other] comes after [element] on [page], in the order the places are found. */
    private fun afterInPage(page: Page, element: String, other: String): Boolean {
        val order = page.texts.map { it.id } + page.pdfs.map { it.id }
        return order.indexOf(other) > order.indexOf(element)
    }

    private fun finishWriting() {
        val editor = controller.textEditorManager
        if (editor.isEditing) editor.finishEditing()
    }

    /** Replaces the replaceable places of [found] with [replacement], an `UpdateTexts` a page; how many. */
    private fun submitReplacements(found: List<Match>, replacement: String): Int {
        var count = 0
        for ((pageId, onPage) in found.filter { it.isReplaceable }.groupBy { it.pageId }) {
            val page = controller.document.pages.firstOrNull { it.id == pageId } ?: continue
            val updated = onPage.groupBy { it.elementId }.mapNotNull { (id, places) ->
                val text = page.texts.firstOrNull { it.id == id } ?: return@mapNotNull null
                val builder = StringBuilder(text.text)
                var limit = Int.MAX_VALUE
                // From the last to the first, so that the offsets before stay true
                for (range in places.mapNotNull { it.sourceRange }.sortedByDescending { it.first }) {
                    if (range.last >= limit || range.last >= builder.length) continue
                    builder.setRange(range.first, range.last + 1, replacement)
                    limit = range.first
                    count++
                }
                val next = builder.toString()
                if (next == text.text) null else text.toData().copy(text = next)
            }
            if (updated.isNotEmpty()) controller.session.submit(UpdateTexts(page.id, updated))
        }
        return count
    }

    /** Shows the next place found, after the last one the first. */
    public fun next() {
        if (matches.isEmpty()) return
        show(if (current + 1 > matches.lastIndex) 0 else current + 1)
    }

    /** Shows the place found before, before the first one the last. */
    public fun previous() {
        if (matches.isEmpty()) return
        show(if (current - 1 < 0) matches.lastIndex else current - 1)
    }

    /** Shows the place found at [index] in [matches], its page centered on it. */
    public fun show(index: Int) {
        val match = matches.getOrNull(index) ?: return
        current = index
        controller.pageManager.jumpToPage(match.pageId, match.pageIndex + 1, match.bounds)
        controller.requestRedraw()
    }

    /** The places of [wanted] (folded) on [page], at [pageIndex]: its texts, then its PDF pages. */
    private suspend fun matchesOn(page: Page, pageIndex: Int, wanted: String): List<Match> {
        val found = ArrayList<Match>(textMatchesOn(page, pageIndex, wanted))
        for (pdf in page.pdfs) {
            val layout = controller.textMarkupManager.layoutOf(pdf) ?: continue
            if (!layout.hasText) continue
            found += pdfMatches(page, pageIndex, pdf.id, layout, wanted)
        }
        for (source in sources) {
            // A source failing finds nothing, the search goes on
            found += try {
                source.matches(controller.document, page, pageIndex, wanted)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                emptyList()
            }
        }
        return found
    }

    /** The places of [wanted] (folded) in the texts of [page], at [pageIndex]: their words and their formulas. */
    private fun textMatchesOn(page: Page, pageIndex: Int, wanted: String): List<Match> {
        val found = ArrayList<Match>()
        val adapter = controller.tileManager.tileRenderer.textAdapter
        if (adapter != null) {
            for (text in page.texts) {
                val layout = try {
                    adapter.layout(text, TextTileAdapter.NO_PAPER)
                } catch (_: Throwable) {
                    null
                } ?: continue
                found += textMatches(page, pageIndex, text, layout, wanted)
            }
        }
        return found
    }

    private fun textMatches(page: Page, pageIndex: Int, text: TextElement, layout: TextBlockLayout, wanted: String): List<Match> {
        val shown = ShownWords.of(layout)
        val blockToPage = Matrix2D().postRotate(text.rotation).postTranslate(text.x, text.y)
        val inWords = occurrences(fold(shown.text), wanted).map { (start, end) ->
            Match(
                page.id, pageIndex, text.id, Source.TEXT, start, end, shown.rects(start, end).map { blockToPage.mapRect(it) },
                sourceRange = shown.sourceRange(start, end, text.text),
                context = Context.of(shown.text, start, end)
            )
        }
        val inFormulas = layout.formulas.flatMap { formula ->
            val box = blockToPage.mapRect(Rect(formula.left, formula.top, formula.left + formula.width, formula.top + formula.height))
            occurrences(fold(formula.latex), wanted).map { (start, end) ->
                val placed = formula.sourceStart >= 0 && text.text.regionMatches(formula.sourceStart, formula.latex, 0, formula.latex.length)
                Match(
                    page.id, pageIndex, text.id, Source.FORMULA, start, end, listOf(box),
                    sourceRange = if (placed) (formula.sourceStart + start) until (formula.sourceStart + end) else null,
                    context = Context.of(formula.latex, start, end)
                )
            }
        }
        return inWords + inFormulas
    }

    private fun pdfMatches(page: Page, pageIndex: Int, pdfId: String, layout: PdfTextLayout, wanted: String): List<Match> {
        val chars = StringBuilder()
        // The index of the character of the layout each character of the text stands for
        val indices = ArrayList<Int>()
        for (index in 0 until layout.charCount) {
            val code = layout.codePointAt(index)
            val char = if (code in 0..0xFFFF) code.toChar() else ' '
            chars.append(char)
            indices += index
        }
        val pointsToMm = pdfPointsToPageMm(layout.widthPt, layout.heightPt, page.widthMm, page.heightMm)
        return occurrences(fold(chars.toString()), wanted).mapNotNull { (start, end) ->
            val rects = layout.lineRects(indices[start], indices[end - 1] + 1).map { pointsToMm.mapRect(it) }
            if (rects.isEmpty()) null else Match(page.id, pageIndex, pdfId, Source.PDF, start, end, rects, context = Context.of(chars.toString(), start, end))
        }
    }

    internal companion object {
        /** How long the document stays unchanged before the places are looked for again. */
        const val REFRESH_DELAY_MS: Long = 400

        /** How many characters of context each side of a place, at most. */
        const val CONTEXT_CHARS: Int = 30

        /**
         * [text] as it is compared: in lower case, the accents of the Latin letters taken off and
         * the spaces of any kind as one space. Each character stays one character, so that the
         * offsets are those of [text].
         */
        fun fold(text: String): String {
            val out = CharArray(text.length)
            for ((i, c) in text.withIndex()) {
                val lower = c.lowercaseChar()
                out[i] = when {
                    lower.isWhitespace() -> ' '
                    else -> FOLDED[lower] ?: lower
                }
            }
            return out.concatToString()
        }

        /** The ranges (start, end exclusive) of [wanted] in [text], not overlapping. */
        fun occurrences(text: String, wanted: String): List<Pair<Int, Int>> {
            if (wanted.isEmpty()) return emptyList()
            val found = ArrayList<Pair<Int, Int>>()
            var from = 0
            while (true) {
                val at = text.indexOf(wanted, from)
                if (at < 0) break
                found += at to at + wanted.length
                from = at + wanted.length
            }
            return found
        }

        /** The Latin letters with an accent and the letter without it. */
        private val FOLDED: Map<Char, Char> = buildMap {
            fun add(letters: String, base: Char) = letters.forEach { put(it, base) }
            add("àáâãäåāăą", 'a')
            add("çćĉċč", 'c')
            add("ďđ", 'd')
            add("èéêëēĕėęě", 'e')
            add("ĝğġģ", 'g')
            add("ĥħ", 'h')
            add("ìíîïĩīĭįı", 'i')
            add("ĵ", 'j')
            add("ķ", 'k')
            add("ĺļľŀł", 'l')
            add("ñńņňŉ", 'n')
            add("òóôõöøōŏő", 'o')
            add("ŕŗř", 'r')
            add("śŝşš", 's')
            add("ţťŧ", 't')
            add("ùúûüũūŭůűų", 'u')
            add("ŵ", 'w')
            add("ýÿŷ", 'y')
            add("źżž", 'z')
            // Typographic quotes and dashes as the ones of a keyboard
            add("‘’‚‛", '\'')
            add("“”„‟", '"')
            add("‐‑‒–—", '-')
        }
    }
}

/**
 * The words of a text block laid out ([TextBlockLayout]) as one text: each word with the spaces
 * after it, a space between two lines when the first ends with none; and where each character is
 * in the block, by the share of its word it is (the advances of the characters are not known).
 */
internal class ShownWords private constructor(
    val text: String,
    private val owners: IntArray,
    private val words: List<io.github.valerioisufi.pageboard.canvas.render.tile.TextWord>,
    /** The offset in the source of each character, -1 for one that is not there (see `TextWord.sourceStart`). */
    private val sources: IntArray
) {

    /**
     * The characters of [source] (the last one included) shown from [start] to [end] (exclusive),
     * when they are one run of it: each character shown the one after the character before, or
     * only spaces between them (a line break of the source shown as a space). `null` otherwise.
     */
    fun sourceRange(start: Int, end: Int, source: String): IntRange? {
        if (start >= end) return null
        var first = -1
        var last = -1
        for (k in start until end) {
            val at = sources[k]
            if (at < 0) {
                // A space put between two lines stands for what is between them in the source
                if (owners[k] < 0) continue
                return null
            }
            if (first < 0) {
                first = at
            } else if (at != last + 1) {
                if (at <= last || !source.substring(last + 1, at).isBlank() || owners[k - 1] >= 0) return null
            }
            last = at
        }
        if (first < 0 || sources[start] < 0 || sources[end - 1] < 0) return null
        return first..last
    }

    /** The rectangles, in millimeters of the block, of the characters from [start] to [end] (exclusive), one per line. */
    fun rects(start: Int, end: Int): List<Rect> {
        val rects = ArrayList<Rect>()
        var k = start
        while (k < end) {
            val owner = owners[k]
            if (owner < 0) {
                k++
                continue
            }
            val word = words[owner]
            val wordStart = firstOf(owner)
            val length = word.text.length.coerceAtLeast(1)
            var last = k
            while (last + 1 < end && owners[last + 1] == owner) last++
            val left = word.left + word.width * (k - wordStart) / length
            val right = word.left + word.width * (last + 1 - wordStart) / length
            val rect = Rect(left, word.lineTop, right, word.lineBottom)
            // On the same line as the one before: one rectangle
            val previous = rects.lastOrNull()
            if (previous != null && previous.top == rect.top && previous.bottom == rect.bottom) {
                rects[rects.lastIndex] = Rect(minOf(previous.left, rect.left), previous.top, maxOf(previous.right, rect.right), previous.bottom)
            } else {
                rects += rect
            }
            k = last + 1
        }
        return rects
    }

    private fun firstOf(owner: Int): Int {
        var k = owners.indexOf(owner)
        return k.coerceAtLeast(0)
    }

    companion object {
        fun of(layout: TextBlockLayout): ShownWords {
            val text = StringBuilder()
            val owners = ArrayList<Int>()
            val sources = ArrayList<Int>()
            var lineTop = Float.NaN
            for ((index, word) in layout.words.withIndex()) {
                if (!lineTop.isNaN() && word.lineTop != lineTop && text.isNotEmpty() && !text.last().isWhitespace()) {
                    text.append(' ')
                    owners += -1
                    sources += -1
                }
                lineTop = word.lineTop
                text.append(word.text)
                repeat(word.text.length) { k ->
                    owners += index
                    sources += if (word.sourceStart >= 0) word.sourceStart + k else -1
                }
            }
            return ShownWords(text.toString(), owners.toIntArray(), layout.words, sources.toIntArray())
        }
    }
}
