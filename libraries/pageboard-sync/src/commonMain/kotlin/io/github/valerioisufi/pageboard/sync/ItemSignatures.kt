package io.github.valerioisufi.pageboard.sync

import io.github.valerioisufi.pageboard.model.DocumentAttachments
import io.github.valerioisufi.pageboard.platform.Sha256
import io.github.valerioisufi.pageboard.sync.protocol.DeviceIdentity
import io.github.valerioisufi.pageboard.sync.protocol.PROTOCOL_VERSION
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.cbor.ByteString

/**
 * A version of an item beside a document as it is offered ([AttachmentVersions]): its [size] and
 * the SHA-256 of its bytes ([sha256], in hexadecimal), signed by the device that made it
 * ([device], [proof], see [itemProof]). A device giving on a version it received gives on its
 * signature (since protocol 6, `docs/plans/protocol-6.md`).
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
internal class ItemVersion(
    val version: String,
    val size: Long,
    val sha256: String,
    val device: String,
    @ByteString val proof: ByteArray
) {
    /** Whether it is well formed and signed by [device] for the item [key] of [documentId]. */
    fun isSigned(documentId: String, key: String): Boolean =
        sha256.length == 64 && sha256.all { it in '0'..'9' || it in 'a'..'f' } && size >= 0 &&
            DeviceIdentity.verify(device, itemProof(documentId, key, version, size, sha256), proof)
}

/** The bytes a device signs for the version [version] of the item [key] of [documentId]. */
internal fun itemProof(documentId: String, key: String, version: String, size: Long, sha256: String): ByteArray =
    "pageboard-sync/$PROTOCOL_VERSION/item|$documentId|$key|$version|$size|$sha256".encodeToByteArray()

/**
 * The signed versions of the items beside the documents of this device (Pure Fabrication): the
 * ones received, with the signature of the device that made them, and the ones made here, hashed
 * and signed by [identity] the first time they are offered. Kept in memory, one version by item:
 * after a restart, a version received is signed again by this device, which then vouches for it.
 */
internal class ItemSignatures(private val identity: () -> DeviceIdentity, private val chunkSize: Int) {
    private val mutex = Mutex()
    private val versions = mutableMapOf<Pair<String, String>, ItemVersion>()

    /** The item [key] of [documentId] as it is here, signed; `null` when it is not here (anymore). */
    suspend fun signed(attachments: DocumentAttachments, documentId: String, key: String): ItemVersion? {
        val version = attachments.version(documentId, key) ?: return null
        mutex.withLock { versions[documentId to key]?.takeIf { it.version == version }?.let { return it } }
        val source = attachments.open(documentId, key) ?: return null
        val hash = Sha256()
        var size = 0L
        try {
            while (size < source.size) {
                val bytes = source.read(size, minOf(chunkSize.toLong(), source.size - size).toInt()) ?: return null
                if (bytes.isEmpty()) break
                hash.update(bytes)
                size += bytes.size
            }
        } finally {
            source.close()
        }
        val sha256 = hash.digestHex()
        val identity = identity()
        val signed = ItemVersion(source.version, size, sha256, identity.publicKey, identity.sign(itemProof(documentId, key, source.version, size, sha256)))
        mutex.withLock { versions[documentId to key] = signed }
        return signed
    }

    /** The items [keys] of [documentId] (all of them by default), signed. */
    suspend fun signedAll(attachments: DocumentAttachments, documentId: String, keys: Collection<String>? = null): Map<String, ItemVersion> =
        (keys ?: attachments.versions(documentId).keys).mapNotNull { key -> signed(attachments, documentId, key)?.let { key to it } }.toMap()

    /** [item], received for [key] of [documentId] and kept here as it came: given on with its signature. */
    suspend fun keep(documentId: String, key: String, item: ItemVersion) = mutex.withLock {
        versions[documentId to key] = item
    }
}
