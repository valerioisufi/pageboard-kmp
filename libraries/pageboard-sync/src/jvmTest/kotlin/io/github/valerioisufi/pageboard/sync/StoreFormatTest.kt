package io.github.valerioisufi.pageboard.sync

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/**
 * The frames between a device and the store have the format of the fixtures the store reads too
 * (`native/iroh-bridge/tests/fixtures/mailbox-frames.txt`, see `src/mailbox/frame.rs`): written
 * byte for byte the same, read back the same.
 */
class StoreFormatTest {
    private val cap = ByteArray(32) { it.toByte() }
    private val slot = "9310c432532701ca59ec6273478adeb1e61f28b58f90dac4a6fb787fafbe3015"

    private val frames = listOf(
        "open" to StoreFrame("open", token = "secret"),
        "put" to StoreFrame("put", cap = cap, records = listOf(StoreFrameRecord(byteArrayOf(1, 2, 3)), StoreFrameRecord(byteArrayOf(4)))),
        "putSlot" to StoreFrame("put", cap = cap, slot = slot, records = listOf(StoreFrameRecord(byteArrayOf(5, 6)))),
        "stored" to StoreFrame("stored", positions = listOf(1, 2, 300)),
        "full" to StoreFrame("full"),
        "refused" to StoreFrame("refused", reason = "too many"),
        "fetch" to StoreFrame("fetch", cap = cap, after = 41, max = 4L * 1024 * 1024),
        "records" to StoreFrame(
            "records",
            records = listOf(StoreFrameRecord(byteArrayOf(7, 8), p = 42), StoreFrameRecord(byteArrayOf(9), p = 43, slot = slot)),
            oldest = 3,
            latest = 70_000
        ),
        "ack" to StoreFrame("ack", cap = cap, reader = ByteArray(16) { (16 + it).toByte() }, position = 42),
        "done" to StoreFrame("done")
    )

    private fun ByteArray.hex(): String = joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }

    @Test
    fun theFramesHaveTheFormatOfTheFixturesOfTheStore() {
        val recorded = File("../../native/iroh-bridge/tests/fixtures/mailbox-frames.txt").readLines()
            .filter { it.isNotBlank() && !it.startsWith("#") }
            .map { it.substringBefore(' ') to it.substringAfter(' ') }
        val written = frames.map { (name, frame) -> name to frame.encode().hex() }
        assertEquals(recorded, written, "The frames now:\n${written.joinToString("\n") { "${it.first} ${it.second}" }}")
        for ((name, hex) in recorded) {
            val bytes = hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
            val frame = assertNotNull(StoreFrame.decode(bytes), name)
            assertEquals(hex, frame.encode().hex(), name)
        }
    }

    @Test
    fun authenticatedAndPolicyFramesRoundTrip() {
        val extras = listOf(
            StoreFrame("put", cap = cap, records = listOf(StoreFrameRecord(byteArrayOf(1, 2))), key = "ownerKey", sig = ByteArray(64) { 3 }),
            StoreFrame("ack", cap = cap, reader = ByteArray(16) { 5 }, position = 7, key = "readerKey", sig = ByteArray(64) { 4 }, members = 4),
            StoreFrame(
                "policy",
                cap = cap,
                key = "ownerKey",
                sig = ByteArray(64) { 9 },
                baseCap = ByteArray(32) { 8 },
                version = 3,
                writers = listOf("a".repeat(64)),
                memberHashes = listOf("a".repeat(64), "b".repeat(64)),
                slotOwners = mapOf("c".repeat(64) to "a".repeat(64))
            )
        )
        for (frame in extras) {
            val encoded = frame.encode()
            val decoded = assertNotNull(StoreFrame.decode(encoded), frame.t)
            assertEquals(encoded.hex(), decoded.encode().hex(), frame.t)
        }
    }
}
