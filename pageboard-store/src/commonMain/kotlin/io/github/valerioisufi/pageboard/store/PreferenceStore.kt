package io.github.valerioisufi.pageboard.store

/**
 * The preferences of an application, as text by key (e.g. those of the editor, written by
 * `EditorPreferences.encode`): the store keeps them without reading them.
 */
public interface PreferenceStore {
    /** The preference [key], or `null` when none is kept. */
    public suspend fun preference(key: String): String?

    /** Keeps [value] as the preference [key] (`null`: forgets it). */
    public suspend fun setPreference(key: String, value: String?)
}

/**
 * The preferences kept for one document, by name (see `docs/plans/reliability-fixes.md`): a store
 * forgets them when the document is deleted for good ([DocumentCatalog.deleteDocument], and every
 * path deleting one: a folder, the trash emptied or expired).
 */
public object DocumentPreferences {
    /** Where the document was left on this device (`DocumentPlace`, see `docs/plans/last-place.md`). */
    public const val PLACE: String = "pageboard.place"

    /** The names of the preferences kept for each document. */
    public val names: List<String> = listOf(PLACE)

    /** The key of the preference [name] of the document [documentId] in a [PreferenceStore]. */
    public fun key(name: String, documentId: String): String = "$name.$documentId"

    /** The keys of every preference of the document [documentId]. */
    public fun keysOf(documentId: String): List<String> = names.map { key(it, documentId) }
}
