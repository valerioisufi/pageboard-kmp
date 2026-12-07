package io.github.valerioisufi.pageboard.sync.protocol

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The keys of the mailboxes and their records (docs/plans/store-and-forward-relay.md, phase 1). */
class MailboxTest {
    /** A key known to the test: 0, 1, 2… 31. */
    private val key = DocumentKey.of(ByteArray(32) { it.toByte() })!!
    private val mailbox = key.mailbox()

    @Test
    fun theDerivationsOfAKeyAreFixed() {
        // Independent of PROTOCOL_VERSION (checked independently in Python: hmac + sha256 with "pageboard-mailbox-v1").
        assertEquals("b9785d6d1fddc95ab00debdf1ad5bb4ba5d1aa12e6a8fce66a8a1fc6d7f1bc3d", mailbox.id)
        assertEquals("091e3da6835d4acf3d7732ae37953faf5f9b352107edc18ef6d912abb5d5ea2e", mailbox.slot("membership"))
        assertEquals(mailbox.id, MailboxKey.fromSecret(key.toByteArray()).id)

        // Owner-bound capability stays deterministic, differs from base capability, and keeps slot/record keys identical
        val ownerBound = MailboxKey.fromSecret(key.toByteArray(), "owner-pub")
        assertContentEquals(mailbox.capability, ownerBound.baseCapability)
        assertNotEquals(mailbox.id, ownerBound.id)
        assertEquals(32, ownerBound.capability.size)
        assertEquals(mailbox.slot("membership"), ownerBound.slot("membership"))
    }

    @Test
    fun noneOfThemComesFromTheTag() {
        val tag = key.tag
        val parts = listOf(mailbox.capability.toHex(), mailbox.id, mailbox.slot("membership"), mailbox.recordKey.toHex())
        for (part in parts) assertFalse(part.startsWith(tag), part)
        // The identifier does not give the capability, and every part differs
        assertEquals(parts.size, parts.toSet().size)
        assertEquals(32, mailbox.capability.size)
        assertEquals(64, mailbox.id.length)
        // Another key, another epoch: another mailbox; the same key, the same one
        assertNotEquals(mailbox.id, DocumentKey.generate().mailbox().id)
        assertEquals(mailbox.id, DocumentKey.of(key.toByteArray())!!.mailbox().id)
        assertNotEquals(mailbox.slot("membership"), mailbox.slot("versions|device"))
    }

    @Test
    fun aRecordOpensInItsMailboxAndPlaceOnly() {
        val seal = RecordSeal(mailbox)
        val payload = "operations of a document".encodeToByteArray()
        val record = seal.seal(RecordPlace.Log, payload)
        assertContentEquals(payload, seal.open(RecordPlace.Log, record))
        // Another place, another mailbox
        assertFailsWith<SyncException> { seal.open(RecordPlace.Slot(mailbox.slot("membership")), record) }
        assertFailsWith<SyncException> { RecordSeal(DocumentKey.generate().mailbox()).open(RecordPlace.Log, record) }
        val slot = seal.seal(RecordPlace.Slot(mailbox.slot("membership")), payload)
        assertContentEquals(payload, seal.open(RecordPlace.Slot(mailbox.slot("membership")), slot))
        assertFailsWith<SyncException> { seal.open(RecordPlace.Slot(mailbox.slot("versions")), slot) }
        // Two seals of the same payload differ (a random nonce)
        assertFalse(seal.seal(RecordPlace.Log, payload).contentEquals(record))
    }

    @Test
    fun aRecordChangedDoesNotOpen() {
        val seal = RecordSeal(mailbox)
        val record = seal.seal(RecordPlace.Log, ByteArray(100) { 7 })
        for (index in listOf(0, 12, record.size / 2, record.size - 1)) {
            val changed = record.copyOf().also { it[index] = (it[index] + 1).toByte() }
            assertFailsWith<SyncException> { seal.open(RecordPlace.Log, changed) }
        }
        assertFailsWith<SyncException> { seal.open(RecordPlace.Log, record.copyOf(record.size - 1)) }
        assertFailsWith<SyncException> { seal.open(RecordPlace.Log, record + 0) }
    }

    @Test
    fun aRecordIsPaddedToAPowerOfTwoFromOneKibibyte() {
        val seal = RecordSeal(mailbox)
        fun sealed(payload: Int) = seal.seal(RecordPlace.Log, ByteArray(payload) { 1 }).size - RecordSeal.OVERHEAD
        assertEquals(1024, sealed(0))
        assertEquals(1024, sealed(1020))
        assertEquals(2048, sealed(1021))
        assertEquals(4096, sealed(3000))
        assertEquals(RecordSeal.MAX_PADDED, sealed(RecordSeal.MAX_PAYLOAD))
        assertContentEquals(ByteArray(RecordSeal.MAX_PAYLOAD) { 1 }, seal.open(RecordPlace.Log, seal.seal(RecordPlace.Log, ByteArray(RecordSeal.MAX_PAYLOAD) { 1 })))
        assertFailsWith<IllegalArgumentException> { seal.seal(RecordPlace.Log, ByteArray(RecordSeal.MAX_PAYLOAD + 1)) }
    }

    @Test
    fun randomBytesAreNeverARecord() {
        val seal = RecordSeal(mailbox)
        val random = Random(17)
        for (size in listOf(0, 1, 27, 28, 100, 1051, 1052, 2076, RecordSeal.MAX_RECORD, RecordSeal.MAX_RECORD + 1)) {
            assertFailsWith<SyncException>("$size bytes") { seal.open(RecordPlace.Log, random.nextBytes(size)) }
        }
    }

    @Test
    fun versionsAreTakenSignedByTheirDeviceAndForTheirAccessOnly() {
        val ada = DeviceIdentity.generate()
        val bob = DeviceIdentity.generate()
        val versions = Versions("folder", ada.publicKey, mapOf("doc" to mapOf("replica" to 7L)))
        val signed = SignedVersions.sign(ada, versions)
        val opened = signed.open("folder")!!
        assertEquals(ada.publicKey, opened.device)
        assertEquals(mapOf("doc" to mapOf("replica" to 7L)), opened.versions)
        // Of another access; signed by another device; changed; not versions at all
        assertNull(signed.open("other"))
        assertFailsWith<IllegalArgumentException> { SignedVersions.sign(bob, versions) }
        assertNull(SignedVersions(signed.bytes, bob.sign(signed.bytes)).open("folder"))
        assertNull(SignedVersions(signed.bytes.copyOf().also { it[it.size - 1] = (it[it.size - 1] + 1).toByte() }, signed.signature).open("folder"))
        assertNull(SignedVersions(Random(3).nextBytes(64), signed.signature).open("folder"))

        // Deeply nested CBOR (10 nested arrays) must be rejected before decoding
        val nested = ByteArray(12) { i -> if (i < 10) 0x81.toByte() else 0x01.toByte() }
        assertNull(SignedVersions(nested, ada.sign("pageboard-sync/versions|".encodeToByteArray() + nested)).open("folder"))
    }

    @Test
    fun aSnapshotIsSignedByItsGiver() {
        val ada = DeviceIdentity.generate()
        val snapshot = SignedSnapshot.sign(ada, "doc", byteArrayOf(1, 2, 3))
        assertTrue(snapshot.isSigned())
        assertEquals(ada.publicKey, snapshot.giver)
        assertFalse(SignedSnapshot("other", snapshot.giver, snapshot.snapshot, snapshot.signature).isSigned())
        assertFalse(SignedSnapshot(snapshot.documentId, DeviceIdentity.generate().publicKey, snapshot.snapshot, snapshot.signature).isSigned())
        assertFalse(SignedSnapshot(snapshot.documentId, snapshot.giver, byteArrayOf(1, 2, 4), snapshot.signature).isSigned())
    }
}
