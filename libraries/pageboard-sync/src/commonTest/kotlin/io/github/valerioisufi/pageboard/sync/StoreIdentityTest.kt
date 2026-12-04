package io.github.valerioisufi.pageboard.sync

import io.github.valerioisufi.pageboard.store.InMemoryKeyValueStorage
import io.github.valerioisufi.pageboard.store.KeyValueDocumentStore
import io.github.valerioisufi.pageboard.sync.protocol.DeviceIdentity
import io.github.valerioisufi.pageboard.sync.protocol.Replica
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** Each store takes an identity slot of its own (`docs/plans/replica-from-device-key.md`, phase 1). */
class StoreIdentityTest {

    @Test
    fun aStoreOfBeforeBindsTheDefaultSlotAndKeepsItsUuidAsFormer() = runTest {
        val slots = mutableMapOf<String, DeviceIdentity>()
        val existingDefault = DeviceIdentity.generate().also { slots[DeviceIdentity.DEFAULT_SLOT] = it }

        val storage = InMemoryKeyValueStorage()
        val before = KeyValueDocumentStore(storage, scope = backgroundScope)
        val oldUuid = before.replicaId()
        assertFalse(Replica.isDerived(oldUuid))

        val bound = StoreIdentity.of(before) { slots.getOrPut(it) { DeviceIdentity.generate() } }
        assertEquals(existingDefault.publicKey, bound.publicKey)
        assertEquals(Replica.of(existingDefault.publicKey), before.replicaId())
        assertEquals(DeviceIdentity.DEFAULT_SLOT, before.identitySlot())
        assertEquals(setOf(oldUuid), before.formerReplicaIds())

        // Reopening reuses the same identity and keeps former replicas untouched
        val reopened = KeyValueDocumentStore(storage, scope = backgroundScope)
        val second = StoreIdentity.of(reopened) { slots.getOrPut(it) { DeviceIdentity.generate() } }
        assertEquals(existingDefault.publicKey, second.publicKey)
        assertEquals(Replica.of(existingDefault.publicKey), reopened.replicaId())
        assertEquals(setOf(oldUuid), reopened.formerReplicaIds())
    }

    @Test
    fun aNewStoreTakesARandomSlotEvenWhenDefaultSlotAlreadyHasAnIdentity() = runTest {
        val slots = mutableMapOf<String, DeviceIdentity>()
        val defaultIdentity = DeviceIdentity.generate().also { slots[DeviceIdentity.DEFAULT_SLOT] = it }

        val firstStore = KeyValueDocumentStore(InMemoryKeyValueStorage(), scope = backgroundScope)
        val secondStore = KeyValueDocumentStore(InMemoryKeyValueStorage(), scope = backgroundScope)

        val first = StoreIdentity.of(firstStore) { slots.getOrPut(it) { DeviceIdentity.generate() } }
        val second = StoreIdentity.of(secondStore) { slots.getOrPut(it) { DeviceIdentity.generate() } }

        assertNotEquals(DeviceIdentity.DEFAULT_SLOT, firstStore.identitySlot())
        assertNotEquals(DeviceIdentity.DEFAULT_SLOT, secondStore.identitySlot())
        assertNotEquals(firstStore.identitySlot(), secondStore.identitySlot())
        assertNotEquals(defaultIdentity.publicKey, first.publicKey)
        assertNotEquals(first.publicKey, second.publicKey)
        assertTrue(firstStore.formerReplicaIds().isEmpty())
        assertTrue(secondStore.formerReplicaIds().isEmpty())
    }

    @Test
    fun aLostIdentityInTheSameSlotMakesANewIdentityAndKeepsThePreviousDerivedReplica() = runTest {
        val slots = mutableMapOf<String, DeviceIdentity>()
        val storage = InMemoryKeyValueStorage()
        val store = KeyValueDocumentStore(storage, scope = backgroundScope)

        val first = StoreIdentity.of(store) { slots.getOrPut(it) { DeviceIdentity.generate() } }
        val slot = store.identitySlot()!!
        val firstReplica = store.replicaId()

        // Identity in that slot lost (e.g. Keychain cleared)
        slots.remove(slot)
        val reopened = KeyValueDocumentStore(storage, scope = backgroundScope)
        val replacement = StoreIdentity.of(reopened) { slots.getOrPut(it) { DeviceIdentity.generate() } }

        assertNotEquals(first.publicKey, replacement.publicKey)
        assertEquals(slot, reopened.identitySlot())
        assertEquals(Replica.of(replacement.publicKey), reopened.replicaId())
        assertEquals(setOf(firstReplica), reopened.formerReplicaIds())
    }
}
