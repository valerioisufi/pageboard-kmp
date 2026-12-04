package io.github.valerioisufi.pageboard.store.testing

import io.github.valerioisufi.pageboard.store.DocumentStore
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The replica binding every [DocumentStore] keeps (`docs/plans/replica-from-device-key.md`):
 * bound to a slot and a replica, keeping its former replicas across restarts, and never removing
 * one. Run on an empty store.
 */
public suspend fun checkReplicas(store: DocumentStore, reopened: suspend () -> DocumentStore) {
    assertNull(store.storedReplicaId())
    assertNull(store.identitySlot())
    assertTrue(store.formerReplicaIds().isEmpty())

    store.bindReplica("0123456789abcdef0123456789abcdef", "slot-1")
    assertEquals("0123456789abcdef0123456789abcdef", store.storedReplicaId())
    assertEquals("0123456789abcdef0123456789abcdef", store.replicaId())
    assertEquals("slot-1", store.identitySlot())
    assertTrue(store.formerReplicaIds().isEmpty())

    // Idempotent when bound to the same replica and slot again
    store.bindReplica("0123456789abcdef0123456789abcdef", "slot-1")
    assertTrue(store.formerReplicaIds().isEmpty())

    // Read again after restart
    store.flush()
    val again = reopened()
    assertEquals("0123456789abcdef0123456789abcdef", again.replicaId())
    assertEquals("slot-1", again.identitySlot())
    assertTrue(again.formerReplicaIds().isEmpty())

    // Re-bound with another identity: previous replica stays among former replicas
    again.bindReplica("fedcba9876543210fedcba9876543210", "slot-1")
    assertEquals("fedcba9876543210fedcba9876543210", again.replicaId())
    assertEquals(setOf("0123456789abcdef0123456789abcdef"), again.formerReplicaIds())

    // Re-bound a third time: both former replicas are kept
    again.bindReplica("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa", "slot-2")
    again.flush()
    val third = reopened()
    assertEquals("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa", third.replicaId())
    assertEquals("slot-2", third.identitySlot())
    assertEquals(
        setOf("0123456789abcdef0123456789abcdef", "fedcba9876543210fedcba9876543210"),
        third.formerReplicaIds()
    )
}
