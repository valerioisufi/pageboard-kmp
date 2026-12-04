package io.github.valerioisufi.pageboard.sync.protocol

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** The replica identifier derived from a device's public key (`docs/plans/replica-from-device-key.md`, phase 1). */
class ReplicaTest {

    @Test
    fun aDerivedReplicaIsFixed128BitsLowercaseHexOfTheDeviceKey() {
        // Cross-checked independently: hashlib.sha256(b"pageboard-sync/replica|abc").hexdigest()[:32]
        assertEquals("718ca0ebae1be516693aaf0bce02e6aa", Replica.of("abc"))
        assertTrue(Replica.isDerived(Replica.of("abc")))
        assertTrue(Replica.isOf(Replica.of("abc"), "abc"))
        assertFalse(Replica.isOf(Replica.of("abc"), "def"))

        val ada = DeviceIdentity.generate()
        val bob = DeviceIdentity.generate()
        val replicaAda = Replica.of(ada.publicKey)
        assertEquals(32, replicaAda.length)
        assertTrue(Replica.isDerived(replicaAda))
        assertTrue(Replica.isOf(replicaAda, ada.publicKey))
        assertFalse(Replica.isOf(replicaAda, bob.publicKey))
        assertNotEquals(replicaAda, Replica.of(bob.publicKey))
    }

    @Test
    fun legacyUuidsAndMalformedStringsAreNotDerivedReplicas() {
        assertFalse(Replica.isDerived("a10804a2-6191-46be-950d-3394ba97cfef"))
        assertFalse(Replica.isDerived("718CA0EBAE1BE516693AAF0BCE02E6AA"))
        assertFalse(Replica.isDerived("718ca0ebae1be516693aaf0bce02e6a"))
        assertFalse(Replica.isDerived("718ca0ebae1be516693aaf0bce02e6aaa"))
        assertFalse(Replica.isDerived("718ca0ebae1be516693aaf0bce02e6ag"))
        assertFalse(Replica.isDerived(""))
    }

    @Test
    fun legacySignedMembershipOpensIntactAndIgnoresDerivedReplicaSpoofing() {
        val ada = DeviceIdentity.generate()
        val bob = DeviceIdentity.generate()
        val carl = DeviceIdentity.generate()
        val mallory = DeviceIdentity.generate()
        val bobUuid = "a10804a2-6191-46be-950d-3394ba97cfef"
        val carlUuid = "b20905b3-6191-46be-950d-3394ba97cfef"

        // Pre-update membership JSON without deviceWritesUpTo (signed on its exact legacy bytes)
        val legacyJson = """{"documentId":"doc-1","owner":"${ada.publicKey}","version":4,"epoch":1,""" +
            """"members":[""" +
            """{"device":"${ada.publicKey}","replica":"ada-uuid","name":"Ada","role":"OWNER","writesUpTo":null},""" +
            """{"device":"${bob.publicKey}","replica":"$bobUuid","name":"Bob","role":"EDITOR","writesUpTo":null},""" +
            """{"device":"${carl.publicKey}","replica":"$carlUuid","name":"Carl","role":"READER","writesUpTo":2}""" +
            """],"removed":[],"ended":false,"keyHash":"h"}"""
        val legacyBytes = legacyJson.encodeToByteArray()
        val signedLegacy = SignedMembership(legacyBytes, ada.sign(legacyBytes))

        val opened = signedLegacy.open(ada.publicKey)!!
        assertEquals(bob.publicKey, opened.deviceOf(bobUuid))
        assertEquals(bob.publicKey, opened.deviceOf(Replica.of(bob.publicKey)))
        assertTrue(opened.knows(bobUuid))
        assertTrue(opened.knows(Replica.of(bob.publicKey)))

        // A reader from before the update writes up to its legacy bound only, never under its derived replica
        assertTrue(opened.mayWrite(carlUuid, 2))
        assertFalse(opened.mayWrite(carlUuid, 3))
        assertFalse(opened.mayWrite(Replica.of(carl.publicKey), 1))

        // Putting Bob's derived replica in Mallory's Member.replica gives Mallory nothing
        val spoofed = Membership(
            "doc-1",
            owner = mallory.publicKey,
            members = listOf(Member(mallory.publicKey, Replica.of(bob.publicKey), "Mallory", Role.OWNER))
        )
        assertEquals(mallory.publicKey, spoofed.deviceOf(Replica.of(mallory.publicKey)))
        assertEquals(null, spoofed.deviceOf(Replica.of(bob.publicKey)))
        assertFalse(spoofed.knows(Replica.of(bob.publicKey)))
        assertFalse(spoofed.mayWrite(Replica.of(bob.publicKey), 1))
    }

    @Test
    fun newMembersOmitEmptyReplicaAndRespectDeviceWritesUpTo() {
        val ada = DeviceIdentity.generate()
        val bob = DeviceIdentity.generate()
        val member = Member(bob.publicKey, name = "Bob", role = Role.READER, writesUpTo = 3, deviceWritesUpTo = 2)
        val membership = Membership("doc-1", ada.publicKey, members = listOf(Member(ada.publicKey, name = "Ada", role = Role.OWNER), member))
        val encoded = membership.encode().decodeToString()
        assertFalse("\"replica\"" in encoded, "empty legacy replica is omitted: $encoded")

        assertTrue(membership.mayWrite(Replica.of(bob.publicKey), 2))
        assertFalse(membership.mayWrite(Replica.of(bob.publicKey), 3))
    }
}
