package io.github.valerioisufi.pageboard.sync.protocol

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.cbor.ByteString

/**
 * A document given through a store to the devices that do not have it, signed by its giver (see
 * `docs/plans/store-and-forward-relay.md`, "What a device leaves"): its [snapshot] as a connection
 * sends it, the document it is of and the device that gives it. Taken only from a device that may
 * give it (its owner, or the giver the folder confirms), as on a connection.
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
public class SignedSnapshot(
    public val documentId: String,
    public val giver: String,
    @ByteString public val snapshot: ByteArray,
    @ByteString internal val signature: ByteArray
) {
    /** Whether [giver] signed it. */
    public fun isSigned(): Boolean = DeviceIdentity.verify(giver, signed(documentId, giver, snapshot), signature)

    public companion object {
        /** The [snapshot] of [documentId], given and signed by [identity]. */
        public fun sign(identity: DeviceIdentity, documentId: String, snapshot: ByteArray): SignedSnapshot =
            SignedSnapshot(documentId, identity.publicKey, snapshot, identity.sign(signed(documentId, identity.publicKey, snapshot)))

        /** What is signed: each part with its length first, after a label of its own. */
        private fun signed(documentId: String, giver: String, snapshot: ByteArray): ByteArray =
            "pageboard-sync/snapshot|${documentId.length}:$documentId|${giver.length}:$giver|".encodeToByteArray() + snapshot
    }
}
