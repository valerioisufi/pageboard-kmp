package io.github.valerioisufi.pageboard.store.testing

import io.github.valerioisufi.pageboard.model.change.DocumentSession
import io.github.valerioisufi.pageboard.model.change.RestyleStrokes
import io.github.valerioisufi.pageboard.model.change.StrokeStyle
import io.github.valerioisufi.pageboard.store.DocumentStore
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/**
 * What every [DocumentStore] keeps of a stroke restyled in place ([RestyleStrokes]): the same
 * stroke, with its new color and width, its inputs and the stamp of its style. Run by the tests of
 * each store, of Pageboard or of an application, on an empty store.
 */
public suspend fun checkRestyledStrokes(store: DocumentStore) {
    val document = SyntheticDocuments.notebook(pages = 1, strokesPerPage = 3, textsPerPage = 0, title = "Restyled")
    store.insertDocument(document)
    val loaded = assertNotNull(store.loadDocument(document.id))
    val page = loaded.pages.single()
    val stroke = page.strokes.first()
    val points = stroke.baseMesh.points
    val session = DocumentSession(loaded)
    assertNotNull(session.submit(RestyleStrokes(page.id, listOf(StrokeStyle(stroke.id, 0xFFC0392B.toInt(), 2.5f)))), "the stroke is restyled")
    store.persistence.saveStrokes(page, listOf(stroke))
    store.flush()

    val reloaded = assertNotNull(store.loadDocument(document.id)).pages.single().strokes.single { it.id == stroke.id }
    assertEquals(0xFFC0392B.toInt(), reloaded.baseBrush.color, "the color")
    assertEquals(2.5f, reloaded.baseBrush.size, "the width")
    assertEquals(points, reloaded.baseMesh.points, "the inputs")
    assertEquals(stroke.updated, reloaded.updated, "the stamp of its style")
    assertEquals(3, assertNotNull(store.loadDocument(document.id)).pages.single().strokes.size, "no copy")
}
