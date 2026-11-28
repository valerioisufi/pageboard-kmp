package io.github.valerioisufi.pageboard.sync.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class InternetSettingsTest {

    /** A secure store in memory. */
    private class Kept(var text: String? = null) {
        fun store() = InternetSettingsStore(read = { text }, write = { text = it })
    }

    @Test
    fun theSettingsAreKept() {
        val kept = Kept()
        assertEquals(InternetSettings(), kept.store().load())
        val settings = InternetSettings(enabled = true, relay = "https://relay.example.com", token = "secret", store = "f00d")
        kept.store().save(settings)
        assertEquals(settings, kept.store().load())
        assertFalse("secret" in settings.toString())
    }

    @Test
    fun theFormatOfVersion1IsRead() {
        // As version 1 writes it: what the devices of the user keep from now on
        val kept = Kept("""{"version":1,"enabled":true,"relay":"https://relay.example.com","token":"secret"}""")
        assertEquals(InternetSettings(true, "https://relay.example.com", "secret"), kept.store().load())
    }

    @Test
    fun theFormatOfVersion1IsReadWithoutAStoreThenWrittenInVersion2() {
        val kept = Kept("""{"version":1,"enabled":true,"relay":"https://relay.example.com","token":"secret","store":"never written by 1"}""")
        val read = kept.store().load()
        assertEquals(InternetSettings(true, "https://relay.example.com", "secret", store = ""), read)
        kept.store().save(read.copy(store = "f00d"))
        assertEquals("""{"version":2,"enabled":true,"relay":"https://relay.example.com","token":"secret","store":"f00d"}""", kept.text)
        assertEquals(read.copy(store = "f00d"), kept.store().load())
    }

    @Test
    fun theFormatOfVersion2IsRead() {
        val kept = Kept("""{"version":2,"enabled":true,"relay":"https://relay.example.com","token":"secret","store":"f00d"}""")
        assertEquals(InternetSettings(true, "https://relay.example.com", "secret", "f00d"), kept.store().load())
    }

    @Test
    fun aValueThisVersionCannotReadIsNeverWrittenOver() {
        for (value in listOf("""{"version":3,"enabled":true,"relays":["a","b"]}""", "not json")) {
            val kept = Kept(value)
            val store = kept.store()
            assertEquals(InternetSettings(), store.load())
            store.save(InternetSettings(enabled = true))
            assertEquals(value, kept.text)
        }
    }
}
