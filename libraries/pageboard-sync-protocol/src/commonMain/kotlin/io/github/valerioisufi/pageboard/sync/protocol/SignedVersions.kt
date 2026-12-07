package io.github.valerioisufi.pageboard.sync.protocol

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.cbor.ByteString
import kotlinx.serialization.cbor.Cbor

/**
 * What a device has of the documents of an access (and of its catalog): by document, the last
 * sequence of each replica, as a connection says it (`KnownVersions`). Left in the mailbox of the
 * access for the members to compact their logs from (see `docs/plans/store-and-forward-relay.md`,
 * "Acknowledging"), so it carries the signature of its device: no connection says who left it.
 *
 * @param sharing the access: the document shared on its own or the shared folder.
 * @param device the device that has them (its [DeviceIdentity.publicKey]).
 */
@Serializable
public class Versions(public val sharing: String, public val device: String, public val versions: Map<String, Map<String, Long>>)

/** [Versions] as they travel: their encoded form, signed by their device. */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
public class SignedVersions(@ByteString public val bytes: ByteArray, @ByteString internal val signature: ByteArray) {
    /**
     * The versions, if signed by their device and of [sharing], otherwise `null`: a device may say
     * what it has, never what another one has.
     */
    public fun open(sharing: String): Versions? {
        if (bytes.isEmpty() || bytes.size > MAX_BYTES || !cborNestsWithin(bytes, MAX_DEPTH)) return null
        val versions = try {
            cbor.decodeFromByteArray(Versions.serializer(), bytes)
        } catch (_: Exception) {
            return null
        }
        if (versions.sharing != sharing) return null
        return versions.takeIf { DeviceIdentity.verify(it.device, signed(bytes), signature) }
    }

    public companion object {
        private const val MAX_BYTES = 1_048_576
        private const val MAX_DEPTH = 6
        private val cbor = Cbor { ignoreUnknownKeys = true }

        /** [versions] signed by [identity], whose device they must be of. */
        public fun sign(identity: DeviceIdentity, versions: Versions): SignedVersions {
            require(versions.device == identity.publicKey) { "Versions of another device" }
            val bytes = cbor.encodeToByteArray(Versions.serializer(), versions)
            return SignedVersions(bytes, identity.sign(signed(bytes)))
        }

        /** What is signed: a label first, so that no other signed value passes for versions. */
        private fun signed(bytes: ByteArray): ByteArray = "pageboard-sync/versions|".encodeToByteArray() + bytes
    }
}
