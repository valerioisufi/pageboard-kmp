package io.github.valerioisufi.pageboard.sync.protocol

import dev.whyoleg.cryptography.CryptographyProvider
import dev.whyoleg.cryptography.algorithms.HMAC
import dev.whyoleg.cryptography.algorithms.SHA256
import io.github.valerioisufi.pageboard.platform.Sha256

/**
 * Derives mailbox credentials from an epoch secret (either an MLS `export_secret` or legacy
 * [DocumentKey]): each component uses HMAC-SHA256 under fixed domain-separated `"pageboard-mailbox-v1"`
 * labels, completely independent of [PROTOCOL_VERSION].
 *
 * When [owner] is supplied, [capability] is bound cryptographically to that owner public key
 * (`SHA-256(baseCapability || owner)`), allowing the untrusted mailbox store to verify policy
 * ownership without learning the capability ahead of time.
 *
 * * [baseCapability]: pre-owner HMAC-derived capability (32 bytes);
 * * [capability]: opens the mailbox at the store (32 bytes, never stored plaintext by the server);
 * * [id]: SHA-256 hex digest of [capability] under which the server indexes the mailbox;
 * * [recordKey]: symmetric AES-256-GCM key of the mailbox records ([RecordSeal]);
 * * [slot]: slot identifier derived from a slot name without revealing it to the server.
 */
public class MailboxKey private constructor(secret: ByteArray, owner: String?) {
    internal constructor(key: DocumentKey) : this(key.toByteArray(), null)

    private val hmac = CryptographyProvider.Default.get(HMAC).keyDecoder(SHA256)
        .decodeFromByteArrayBlocking(HMAC.Key.Format.RAW, secret)

    private fun derive(label: String): ByteArray = hmac.signatureGenerator().generateSignatureBlocking(label.encodeToByteArray())

    private val baseCapabilityBytes: ByteArray = derive("$PREFIX/mailbox")

    /** Pre-owner HMAC-derived mailbox capability (32 bytes). */
    public val baseCapability: ByteArray get() = baseCapabilityBytes.copyOf()

    private val capabilityBytes: ByteArray = if (owner != null && owner.isNotEmpty()) {
        CryptographyProvider.Default.get(SHA256).hasher()
            .hashBlocking(baseCapabilityBytes + owner.encodeToByteArray())
    } else {
        baseCapabilityBytes
    }

    /** What opens the mailbox at the store (32 bytes). */
    public val capability: ByteArray get() = capabilityBytes.copyOf()

    /** The identifier of the mailbox at the store, in hexadecimal: the SHA-256 of [capability]. */
    public val id: String = Sha256.of(capabilityBytes)

    /** The key of the records of the mailbox (32 bytes, see [RecordSeal]). */
    internal val recordKey: ByteArray = derive("$PREFIX/mailbox-records")

    /** The identifier of the slot [name] of the mailbox, in hexadecimal: the name is not given to the store. */
    public fun slot(name: String): String = derive("$PREFIX/mailbox-slot|${name.length}:$name").toHex()

    override fun toString(): String = "MailboxKey($id)"

    public companion object {
        private const val PREFIX = "pageboard-mailbox-v1"

        /** Derives mailbox keys directly from a non-empty [secret] (such as an MLS exported secret). */
        public fun fromSecret(secret: ByteArray): MailboxKey = fromSecret(secret, owner = null)

        /**
         * Derives mailbox keys from [secret] and binds [capability] to [owner] when non-null and
         * non-blank so the mailbox store can verify owner-signed access policies.
         */
        public fun fromSecret(secret: ByteArray, owner: String?): MailboxKey {
            require(secret.isNotEmpty()) { "Mailbox secret must not be empty" }
            return MailboxKey(secret.copyOf(), owner?.takeIf { it.isNotEmpty() })
        }
    }
}

/** The mailbox of this key at a store of the changes left for the devices offline (see [MailboxKey]). */
public fun DocumentKey.mailbox(): MailboxKey = MailboxKey(this)

internal fun ByteArray.toHex(): String = joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }
