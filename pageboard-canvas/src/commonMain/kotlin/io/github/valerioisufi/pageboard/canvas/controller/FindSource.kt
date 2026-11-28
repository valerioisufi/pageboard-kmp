package io.github.valerioisufi.pageboard.canvas.controller

import io.github.valerioisufi.pageboard.model.Document
import io.github.valerioisufi.pageboard.model.Page

/**
 * Gives the places of a text looked for on a page that the editor cannot find itself: e.g. in the
 * handwriting read by the device (see `docs/plans/find-replace.md`). Given to the search of the
 * document by the extensions of the editor ([DocumentFind.sources]); what it finds is never
 * replaced unless it says where in the source of a text it is (`DocumentFind.Match.sourceRange`).
 */
public fun interface FindSource {
    /**
     * The places of [query] on [page] of [document], at [pageIndex], in the order of the page;
     * [query] is folded (see [fold]), as what it is compared with must be.
     */
    public suspend fun matches(document: Document, page: Page, pageIndex: Int, query: String): List<DocumentFind.Match>

    public companion object {
        /**
         * [text] as the search compares it: in lower case, the accents of the Latin letters taken
         * off, the spaces of any kind one space; each character stays one character.
         */
        public fun fold(text: String): String = DocumentFind.fold(text)

        /** The ranges (start, end exclusive) of [query] in [text], both folded, not overlapping. */
        public fun occurrences(text: String, query: String): List<Pair<Int, Int>> = DocumentFind.occurrences(text, query)
    }
}
