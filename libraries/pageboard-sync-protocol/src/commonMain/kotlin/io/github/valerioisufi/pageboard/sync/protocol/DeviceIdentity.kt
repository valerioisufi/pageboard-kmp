package io.github.valerioisufi.pageboard.sync.protocol

import dev.whyoleg.cryptography.CryptographyProvider
import dev.whyoleg.cryptography.algorithms.EC
import dev.whyoleg.cryptography.algorithms.ECDSA
import dev.whyoleg.cryptography.algorithms.SHA256
import io.github.valerioisufi.pageboard.platform.SecureStore
import io.github.valerioisufi.pageboard.platform.SecureStoreResult
import io.github.valerioisufi.pageboard.platform.Sha256
import kotlin.io.encoding.Base64

/**
 * Who this device is to the others (an ECDSA P-256 key pair): it proves it at every connection
 * ([sign]), so that the devices know who they work with, whatever key of a document it has (a
 * device removed from a document cannot pass for another one). [publicKey] names it in the
 * memberships of the documents (see [Membership]).
 */
public class DeviceIdentity private constructor(private val privateKey: ECDSA.PrivateKey, public val publicKey: String) {

    /** The signature of [bytes] by this device. */
    public fun sign(bytes: ByteArray): ByteArray = privateKey.signatureGenerator(SHA256, ECDSA.SignatureFormat.RAW).generateSignatureBlocking(bytes)

    override fun toString(): String = "DeviceIdentity(${fingerprint(publicKey)})"

    public companion object {
        /** The default slot in [SecureStore] keeping the device identity of before. */
        public const val DEFAULT_SLOT: String = "pageboard-sync-identity"
        private val ecdsa get() = CryptographyProvider.Default.get(ECDSA)
        private val base64 = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT_OPTIONAL)

        /** A new identity. */
        public fun generate(): DeviceIdentity {
            val pair = ecdsa.keyPairGenerator(EC.Curve.P256).generateKeyBlocking()
            return DeviceIdentity(pair.privateKey, base64.encode(pair.publicKey.encodeToByteArrayBlocking(EC.PublicKey.Format.DER)))
        }

        /** The identity kept in the [SecureStore] under [DEFAULT_SLOT] (made the first time). */
        public fun ofThisDevice(): DeviceIdentity = ofThisDevice(DEFAULT_SLOT)

        /** The identity kept in the [SecureStore] under [slot] (made the first time). */
        public fun ofThisDevice(slot: String): DeviceIdentity {
            when (val result = SecureStore.readResult(slot)) {
                is SecureStoreResult.Found -> return decode(result.value)
                    ?: throw IllegalStateException("Stored device identity in slot '$slot' is unreadable")
                is SecureStoreResult.Error -> throw IllegalStateException(
                    "Cannot read device identity from slot '$slot': ${result.message}",
                    result.cause
                )
                SecureStoreResult.NotFound -> Unit
            }
            val identity = generate()
            SecureStore.write(slot, identity.encode())
            return identity
        }

        /** Whether [signature] is the one of [bytes] by the device [publicKey]. */
        public fun verify(publicKey: String, bytes: ByteArray, signature: ByteArray): Boolean = try {
            val key = ecdsa.publicKeyDecoder(EC.Curve.P256).decodeFromByteArrayBlocking(EC.PublicKey.Format.DER, base64.decode(publicKey))
            key.signatureVerifier(SHA256, ECDSA.SignatureFormat.RAW).tryVerifySignatureBlocking(bytes, signature)
        } catch (_: Exception) {
            false
        }

        /** A short name of the device [publicKey] (e.g. in the invitations, see [Invitation.owner]). */
        public fun fingerprint(publicKey: String): String = Sha256.of(publicKey.encodeToByteArray()).take(16)

        private fun DeviceIdentity.encode(): String =
            base64.encode(privateKey.encodeToByteArrayBlocking(EC.PrivateKey.Format.DER)) + "." + publicKey

        private fun decode(stored: String): DeviceIdentity? = try {
            val (private, public) = stored.split('.')
            DeviceIdentity(ecdsa.privateKeyDecoder(EC.Curve.P256).decodeFromByteArrayBlocking(EC.PrivateKey.Format.DER, base64.decode(private)), public)
        } catch (_: Exception) {
            null
        }
    }
}
