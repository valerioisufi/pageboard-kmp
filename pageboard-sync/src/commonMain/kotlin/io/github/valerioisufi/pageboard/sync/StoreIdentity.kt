package io.github.valerioisufi.pageboard.sync

import io.github.valerioisufi.pageboard.model.newElementId
import io.github.valerioisufi.pageboard.store.OperationLog
import io.github.valerioisufi.pageboard.sync.protocol.DeviceIdentity
import io.github.valerioisufi.pageboard.sync.protocol.ExperimentalSyncApi
import io.github.valerioisufi.pageboard.sync.protocol.Replica

/**
 * Binds an [OperationLog] (a store of documents) to a [DeviceIdentity] of its own before any
 * document, catalog, or synchronization opens it (`docs/plans/replica-from-device-key.md`):
 *
 * * a store already holding a replica of before (no bound slot yet) takes
 *   [DeviceIdentity.DEFAULT_SLOT], keeping the identity its memberships already name;
 * * a new store takes a fresh slot of its own, never the default one, so reinstalling an app or
 *   opening a second store never reuses a replica from another store;
 * * when the identity in its slot changes or is lost, the store keeps its previous replica among
 *   [OperationLog.formerReplicaIds] and takes `Replica.of(identity.publicKey)` as its current one.
 */
@ExperimentalSyncApi
public object StoreIdentity {

    /**
     * Returns the [DeviceIdentity] bound to [store], binding [store]'s replica to it when it is not
     * already.
     */
    public suspend fun of(
        store: OperationLog,
        identityForSlot: (slot: String) -> DeviceIdentity = DeviceIdentity::ofThisDevice
    ): DeviceIdentity {
        val existingReplica = store.storedReplicaId()
        val existingSlot = store.identitySlot()
        val slot = existingSlot ?: if (existingReplica != null) DeviceIdentity.DEFAULT_SLOT else "${DeviceIdentity.DEFAULT_SLOT}-${newElementId()}"
        val identity = identityForSlot(slot)
        val derived = Replica.of(identity.publicKey)
        if (existingReplica != derived || existingSlot != slot) {
            store.bindReplica(derived, slot)
        }
        return identity
    }
}
