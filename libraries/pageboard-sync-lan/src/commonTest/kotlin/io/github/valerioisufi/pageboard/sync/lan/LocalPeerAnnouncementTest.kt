package io.github.valerioisufi.pageboard.sync.lan

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class LocalPeerAnnouncementTest {

    @Test
    fun roundTripThroughTxtAttributesAndLanServicePreservesFieldsWithoutDocumentTags() {
        val original = LocalPeerAnnouncement(
            endpointId = "3f7e8a1b9c0d",
            name = "  Studio iPad  ",
            wireVersion = 2,
            port = 41234,
            host = "192.168.1.42"
        )
        val txt = original.toTxtAttributes()
        assertEquals(setOf("v", "i", "n"), txt.keys)
        assertFalse(txt.keys.any { it.startsWith("t") || it.contains("doc", ignoreCase = true) })

        val parsed = assertNotNull(LocalPeerAnnouncement.fromService(LanService("peer", "192.168.1.42", 41234, txt)))
        assertEquals("3f7e8a1b9c0d", parsed.endpointId)
        assertEquals("Studio iPad", parsed.name)
        assertEquals(2, parsed.wireVersion)
        assertEquals(41234, parsed.port)
        assertEquals("192.168.1.42", parsed.host)
        assertEquals("3f7e8a1b9c0d 192.168.1.42:41234", parsed.toIrohAddress())
    }

    @Test
    fun ipv6HostFormatsWithBracketsInIrohAddress() {
        val announcement = LocalPeerAnnouncement(
            endpointId = "peer-v6",
            name = "MacBook",
            wireVersion = 2,
            port = 50000,
            host = "fe80::1"
        )
        assertEquals("peer-v6 [fe80::1]:50000", announcement.toIrohAddress())
    }

    @Test
    fun longNamesAreTruncatedInTxtAndParsing() {
        val longName = "A".repeat(120)
        val announcement = LocalPeerAnnouncement("node-1", longName, 2, 12345, "127.0.0.1")
        val txt = announcement.toTxtAttributes()
        assertEquals(LocalPeerAnnouncement.MAX_NAME_LENGTH, txt["n"]?.length)

        val parsed = assertNotNull(
            LocalPeerAnnouncement.fromService(
                LanService("node-1", "127.0.0.1", 12345, mapOf("v" to "2", "i" to "node-1", "n" to longName))
            )
        )
        assertEquals(LocalPeerAnnouncement.MAX_NAME_LENGTH, parsed.name.length)
    }

    @Test
    fun missingOrInvalidFieldsReturnNull() {
        assertNull(LocalPeerAnnouncement.fromService(LanService("x", "", 1234, mapOf("v" to "2", "i" to "abc"))))
        assertNull(LocalPeerAnnouncement.fromService(LanService("x", "127.0.0.1", 0, mapOf("v" to "2", "i" to "abc"))))
        assertNull(LocalPeerAnnouncement.fromService(LanService("x", "127.0.0.1", 1234, mapOf("v" to "0", "i" to "abc"))))
        assertNull(LocalPeerAnnouncement.fromService(LanService("x", "127.0.0.1", 1234, mapOf("v" to "not-int", "i" to "abc"))))
        assertNull(LocalPeerAnnouncement.fromService(LanService("x", "127.0.0.1", 1234, mapOf("v" to "2"))))
        assertNull(LocalPeerAnnouncement.fromService(LanService("x", "127.0.0.1", 1234, mapOf("v" to "2", "i" to "has space"))))
        assertNull(LocalPeerAnnouncement.fromService(LanService("x", "127.0.0.1", 1234, mapOf("v" to "2", "i" to "a".repeat(200)))))
    }
}
