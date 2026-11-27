package io.github.valerioisufi.pageboard.sync.protocol

import dev.whyoleg.cryptography.CryptographyProvider
import dev.whyoleg.cryptography.algorithms.HMAC
import dev.whyoleg.cryptography.algorithms.SHA256
import io.github.valerioisufi.pageboard.platform.Sha256

/**
 * What the key of an access at one epoch gives for a store of the changes left for the devices
 * offline (see `docs/plans/store-and-forward-relay.md`, "Mailboxes"): each part an HMAC-SHA256 of
 * the key with a label of its own holding [PROTOCOL_VERSION], none of them from the tag, so that
 * knowing the tag (announced on the local network) opens nothing, and another version of the
 * protocol opens other mailboxes.
 *
 * * [capability]: what opens the mailbox at the store, given to it and never kept by it;
 * * [id]: what the store keeps the mailbox under, the SHA-256 of [capability] (it does not give the
 *   capability back);
 * * [recordKey]: the key of the records ([RecordSeal]);
 * * [slot]: the identifier of a slot of the mailbox, by its name.
 */
public class MailboxKey internal constructor(key: DocumentKey) {
    private val hmac = CryptographyProvider.Default.get(HMAC).keyDecoder(SHA256)
        .decodeFromByteArrayBlocking(HMAC.Key.Format.RAW, key.toByteArray())

    private fun derive(label: String): ByteArray = hmac.signatureGenerator().generateSignatureBlocking(label.encodeToByteArray())

    /** What opens the mailbox at the store (32 bytes). */
    public val capability: ByteArray get() = capabilityBytes.copyOf()
    private val capabilityBytes: ByteArray = derive("$PREFIX/mailbox")

    /** The identifier of the mailbox at the store, in hexadecimal: the SHA-256 of [capability]. */
    public val id: String = Sha256.of(capabilityBytes)

    /** The key of the records of the mailbox (32 bytes, see [RecordSeal]). */
    internal val recordKey: ByteArray = derive("$PREFIX/mailbox-records")

    /** The identifier of the slot [name] of the mailbox, in hexadecimal: the name is not given to the store. */
    public fun slot(name: String): String = derive("$PREFIX/mailbox-slot|${name.length}:$name").toHex()

    override fun toString(): String = "MailboxKey($id)"

    private companion object {
        val PREFIX = "pageboard-sync/$PROTOCOL_VERSION"
    }
}

/** The mailbox of this key at a store of the changes left for the devices offline (see [MailboxKey]). */
public fun DocumentKey.mailbox(): MailboxKey = MailboxKey(this)

internal fun ByteArray.toHex(): String = joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }
