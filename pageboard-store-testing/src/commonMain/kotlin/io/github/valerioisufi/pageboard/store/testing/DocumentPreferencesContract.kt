package io.github.valerioisufi.pageboard.store.testing

import io.github.valerioisufi.pageboard.store.DocumentPreferences
import io.github.valerioisufi.pageboard.store.DocumentStore
import io.github.valerioisufi.pageboard.store.PreferenceStore
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.first

/**
 * The preferences of a document ([DocumentPreferences]) every [DocumentStore] keeping preferences
 * forgets with it (see `docs/plans/reliability-fixes.md`): deleted for good on its own, in a folder
 * deleted, by the trash emptied; kept while the document is in the trash. Run on an empty store.
 */
public suspend fun <S> checkDocumentPreferencesForgotten(store: S) where S : DocumentStore, S : PreferenceStore {
    suspend fun place(documentId: String) = store.preference(DocumentPreferences.key(DocumentPreferences.PLACE, documentId))
    suspend fun leave(documentId: String) = store.setPreference(DocumentPreferences.key(DocumentPreferences.PLACE, documentId), "{\"v\":1}")

    val alone = store.createDocument("Alone")
    assertTrue(store.createFolder("Math", null))
    val math = store.folders.first().single()
    val inFolder = store.createDocument("Rings", folderId = math.id)
    val trashed = store.createDocument("Trashed")
    val kept = store.createDocument("Kept")
    for (document in listOf(alone, inFolder, trashed, kept)) leave(document.id)
    store.setPreference("pageboard.editor", "{}")

    // In the trash: the place is kept, the document may come back
    assertTrue(store.trashDocument(trashed.id))
    assertEquals("{\"v\":1}", place(trashed.id))

    assertTrue(store.deleteDocument(alone.id))
    assertNull(place(alone.id))
    assertTrue(store.deleteFolder(math.id))
    assertNull(place(inFolder.id))
    store.purgeTrash(before = Long.MAX_VALUE)
    assertNull(place(trashed.id))

    // The others untouched
    assertEquals("{\"v\":1}", place(kept.id))
    assertEquals("{}", store.preference("pageboard.editor"))
}
