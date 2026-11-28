package io.github.valerioisufi.pageboard.search

import io.github.valerioisufi.pageboard.handwriting.HandwritingReading
import io.github.valerioisufi.pageboard.store.DocumentStore
import io.github.valerioisufi.pageboard.store.PreferenceStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

/**
 * The reading of the handwriting for the search, as the settings choose it (Controller): the
 * readers of the device ([reading]), the language the notes are read in, and whether they are read
 * at all. Its [source] is the [HandwritingSearchSource] of a search; a change here reads the
 * library again (the blocks read already are kept).
 *
 * With [preferences], whether the handwriting is read is kept across launches
 * (`docs/plans/reliability-fixes.md`): [restore] reads it, [setEnabled] writes it.
 */
public class HandwritingSearch(
    public val reading: HandwritingReading,
    language: String,
    enabled: Boolean = true,
    private val preferences: PreferenceStore? = null
) {
    private val writes = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val languageState = MutableStateFlow(language)
    private val enabledState = MutableStateFlow(enabled)
    private val readersState = MutableStateFlow(0)

    /** The language the handwriting is read in, as a BCP 47 tag. */
    public val language: StateFlow<String> = languageState.asStateFlow()

    /** Whether the handwriting is read. */
    public val isEnabled: StateFlow<Boolean> = enabledState.asStateFlow()

    private val liveReadingState = MutableStateFlow(false)

    /**
     * Whether the line just written is read and offered as text beside it, while writing (see
     * `docs/plans/live-handwriting.md`): off by default.
     */
    public val liveReading: StateFlow<Boolean> = liveReadingState.asStateFlow()

    /** Reads the line just written while writing or not, kept in the [preferences] when there are some. */
    public fun setLiveReading(enabled: Boolean) {
        if (liveReadingState.value == enabled) return
        liveReadingState.value = enabled
        val store = preferences ?: return
        val text = encodeEnabled(enabled)
        writes.launch { store.setPreference(LIVE_READING_KEY, text) }
    }

    /** Reads the handwriting or not, kept in the [preferences] when there are some. */
    public fun setEnabled(enabled: Boolean) {
        if (enabledState.value == enabled) return
        enabledState.value = enabled
        val store = preferences ?: return
        val text = encodeEnabled(enabled)
        writes.launch { store.setPreference(ENABLED_KEY, text) }
    }

    /**
     * Takes whether the handwriting is read as kept in the [preferences] (as given to the
     * constructor when nothing is kept, or a value not understood), and whether it is read while
     * writing (off when nothing is kept): before the search starts.
     */
    public suspend fun restore() {
        val store = preferences ?: return
        store.preference(ENABLED_KEY)?.let(::decodeEnabled)?.let { enabledState.value = it }
        // Absent (kept before it existed) or not understood: off
        store.preference(LIVE_READING_KEY)?.let(::decodeEnabled)?.let { liveReadingState.value = it }
    }

    public fun setLanguage(language: String) {
        languageState.value = language
    }

    /** Says that the readers changed (a model of a language downloaded or deleted). */
    public fun readersChanged() {
        readersState.value++
    }

    /** Emits at every change of the settings or of the readers. */
    public val changes: Flow<Unit> = combine(languageState, enabledState, readersState) { _, _, _ -> }.drop(1)

    private var lastSource: HandwritingSearchSource? = null

    /** The source of a search of [store] keeping its readings in [index]. */
    public fun source(store: DocumentStore, index: SearchIndex): HandwritingSearchSource = HandwritingSearchSource(
        store = store,
        index = index,
        reading = reading,
        language = { languageState.value },
        isEnabled = { enabledState.value },
        changes = changes
    ).also { lastSource = it }

    /** The handwriting of a page, through the last [source] made (see [HandwritingSearchSource.pageText]). */
    public suspend fun pageText(documentId: String, pageId: String): String? = lastSource?.pageText(documentId, pageId)

    /**
     * The readings of the blocks of [documentId] kept by the index, through the last [source] made
     * (see [HandwritingSearchSource.readings]): what the search of the document finds in the
     * handwriting, nothing read for it.
     */
    public suspend fun readings(documentId: String): Map<String, StoredHandwriting> = lastSource?.readings(documentId).orEmpty()
}

/** The key of the switch of the handwriting in a [PreferenceStore]. */
internal const val ENABLED_KEY: String = "pageboard.search.handwriting"

/** The key of the switch of the reading while writing in a [PreferenceStore], the format of [encodeEnabled]. */
internal const val LIVE_READING_KEY: String = "pageboard.search.handwriting.live"

/** The version of the format of the switch ([encodeEnabled]). */
private const val ENABLED_FORMAT_VERSION = 1

/** The switch as a short JSON object with the version of its format. */
internal fun encodeEnabled(enabled: Boolean): String = buildJsonObject {
    put("v", ENABLED_FORMAT_VERSION)
    put("enabled", enabled)
}.toString()

/** The switch written by [encodeEnabled], `null` when [text] is of another version or not understood. */
internal fun decodeEnabled(text: String): Boolean? {
    val root = try {
        Json.parseToJsonElement(text) as? JsonObject
    } catch (_: Exception) {
        null
    } ?: return null
    if ((root["v"] as? JsonPrimitive)?.intOrNull != ENABLED_FORMAT_VERSION) return null
    return (root["enabled"] as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull
}
