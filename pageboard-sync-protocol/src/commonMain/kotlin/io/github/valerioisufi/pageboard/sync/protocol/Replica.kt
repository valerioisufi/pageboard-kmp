package io.github.valerioisufi.pageboard.sync.protocol

import io.github.valerioisufi.pageboard.platform.Sha256

/**
 * The replica identifier bound to a device's public key by construction (`docs/plans/replica-from-device-key.md`):
 * the first 32 lowercase hexadecimal characters (128 bits) of the SHA-256 of
 * `"pageboard-sync/replica|"` followed by the device's [DeviceIdentity.publicKey].
 *
 * A replica derived this way says its device without consulting any membership; a replica created
 * before this binding was a UUID (36 characters with hyphens), so [isDerived] tells them apart.
 */
public object Replica {
    private const val PREFIX = "pageboard-sync/replica|"
    private const val HEX_LENGTH = 32

    /** The replica derived from [publicKey]. */
    public fun of(publicKey: String): String =
        Sha256.of((PREFIX + publicKey).encodeToByteArray()).take(HEX_LENGTH)

    /** Whether [replica] has the form of a derived replica (32 lowercase hexadecimal characters). */
    public fun isDerived(replica: String): Boolean =
        replica.length == HEX_LENGTH && replica.all { it in '0'..'9' || it in 'a'..'f' }

    /** Whether [replica] is the derived replica of [device]. */
    public fun isOf(replica: String, device: String): Boolean = replica == of(device)
}
