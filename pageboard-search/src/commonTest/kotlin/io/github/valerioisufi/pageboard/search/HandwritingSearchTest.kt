package io.github.valerioisufi.pageboard.search

import io.github.valerioisufi.pageboard.handwriting.HandwritingEngines
import io.github.valerioisufi.pageboard.handwriting.HandwritingReading
import io.github.valerioisufi.pageboard.store.PreferenceStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/** The switch of the handwriting of the search is kept across launches (`docs/plans/reliability-fixes.md`). */
class HandwritingSearchTest {
    private class MemoryPreferences : PreferenceStore {
        val values = mutableMapOf<String, String>()
        override suspend fun preference(key: String): String? = values[key]
        override suspend fun setPreference(key: String, value: String?) {
            if (value == null) values.remove(key) else values[key] = value
        }
    }

    private fun search(preferences: PreferenceStore?) = HandwritingSearch(HandwritingReading(HandwritingEngines(emptyList())), language = "it", preferences = preferences)

    @Test
    fun theSwitchTurnedOffStaysOffAtTheNextLaunch() = runTest {
        val preferences = MemoryPreferences()
        val first = search(preferences)
        first.restore()
        assertTrue(first.isEnabled.value, "on until chosen")
        first.setEnabled(false)
        withContext(Dispatchers.Default) { withTimeout(5_000) { while (ENABLED_KEY !in preferences.values) delay(10) } }

        val next = search(preferences)
        next.restore()
        assertFalse(next.isEnabled.value)
    }

    @Test
    fun aValueNotUnderstoodLeavesTheSwitchAsGiven() = runTest {
        val preferences = MemoryPreferences()
        preferences.values[ENABLED_KEY] = "{\"v\":2,\"enabled\":false}"
        val search = search(preferences)
        search.restore()
        assertTrue(search.isEnabled.value)
        // Without preferences: nothing kept, nothing read
        search(null).apply { restore(); assertTrue(isEnabled.value) }
    }

    @Test
    fun theFormatOfTheSwitch() {
        assertEquals(false, decodeEnabled(encodeEnabled(false)))
        assertEquals(true, decodeEnabled(encodeEnabled(true)))
        assertNull(decodeEnabled("{\"v\":1,\"enabled\":\"no\"}"))
        assertNull(decodeEnabled("{\"v\":1}"))
        assertNull(decodeEnabled("off"))
    }

    @Test
    fun readingWhileWritingIsOffUntilTurnedOnAndKept() = runTest {
        val preferences = MemoryPreferences()
        // The preferences of before it existed: the switch of the search alone
        preferences.values[ENABLED_KEY] = encodeEnabled(true)
        val first = search(preferences)
        first.restore()
        assertFalse(first.liveReading.value, "off by default")
        first.setLiveReading(true)
        withContext(Dispatchers.Default) { withTimeout(5_000) { while (LIVE_READING_KEY !in preferences.values) delay(10) } }

        val next = search(preferences)
        next.restore()
        assertTrue(next.liveReading.value)
        assertTrue(next.isEnabled.value, "the other switch as it was")
    }
}
