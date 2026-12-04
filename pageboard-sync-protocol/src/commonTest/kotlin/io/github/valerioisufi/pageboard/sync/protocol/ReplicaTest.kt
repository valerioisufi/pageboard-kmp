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
}
