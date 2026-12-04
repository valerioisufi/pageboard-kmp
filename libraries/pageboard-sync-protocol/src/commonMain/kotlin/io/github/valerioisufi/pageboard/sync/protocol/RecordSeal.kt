package io.github.valerioisufi.pageboard.sync.protocol

import dev.whyoleg.cryptography.CryptographyProvider
import dev.whyoleg.cryptography.algorithms.AES
import dev.whyoleg.cryptography.operations.AuthenticatedCipher
import kotlin.coroutines.cancellation.CancellationException

/**
 * Where a record is in its mailbox: the log, where records are appended, or a slot, where the
 * latest replaces the one before, by the identifier the store keeps it under ([MailboxKey.slot]):
 * a record fetched from a slot opens with the identifier the store gives with it, so that the store
 * cannot move it to another slot.
 */
public sealed class RecordPlace {
    internal abstract val label: String

    /** The log of the mailbox. */
    public data object Log : RecordPlace() {
        override val label: String = "log"
    }

    /** The slot of identifier [id] (see [MailboxKey.slot]). */
    public data class Slot(val id: String) : RecordPlace() {
        override val label: String = "slot|${id.length}:$id"
    }
}

/**
 * Seals and opens the records of the mailbox of [mailbox] (see `docs/plans/store-and-forward-relay.md`,
 * "Mailboxes"): the payload with its length first, padded with zeros to the next power of two from
 * [MIN_PADDED] (so that the sizes tell less), encrypted with the key of the records (AES-256-GCM, a
 * random nonce), the version of the protocol, the mailbox and the place authenticated with it. A
 * record of another mailbox, place or version does not open.
 */
public class RecordSeal(private val mailbox: MailboxKey) {
    private val cipher: AuthenticatedCipher =
        CryptographyProvider.Default.get(AES.GCM).keyDecoder().decodeFromByteArrayBlocking(AES.Key.Format.RAW, mailbox.recordKey).cipher()

    /**
     * [payload] sealed as a record of [place].
     *
     * @throws IllegalArgumentException when it is larger than [MAX_PAYLOAD].
     */
    public fun seal(place: RecordPlace, payload: ByteArray): ByteArray {
        require(payload.size <= MAX_PAYLOAD) { "A payload of ${payload.size} bytes, more than $MAX_PAYLOAD" }
        val plain = ByteArray(paddedSize(LENGTH_BYTES + payload.size))
        val n = payload.size
        plain[0] = (n ushr 24).toByte()
        plain[1] = (n ushr 16).toByte()
        plain[2] = (n ushr 8).toByte()
        plain[3] = n.toByte()
        payload.copyInto(plain, LENGTH_BYTES)
        return cipher.encryptBlocking(plain, associatedData(place))
    }

    /**
     * The payload of [record], a record of [place].
     *
     * @throws SyncException when it is not a record of this mailbox and place, of this version,
     *   was changed, or its padding or its length is not the one of a record.
     */
    public fun open(place: RecordPlace, record: ByteArray): ByteArray {
        if (record.size > MAX_RECORD || record.size < OVERHEAD + MIN_PADDED) throw SyncException("A record of ${record.size} bytes")
        val plain = try {
            cipher.decryptBlocking(record, associatedData(place))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw SyncException("A record not of this mailbox", e)
        }
        if (plain.size != paddedSize(plain.size)) throw SyncException("A record not padded")
        val n = ((plain[0].toInt() and 0xFF) shl 24) or ((plain[1].toInt() and 0xFF) shl 16) or
            ((plain[2].toInt() and 0xFF) shl 8) or (plain[3].toInt() and 0xFF)
        if (n < 0 || n > plain.size - LENGTH_BYTES || paddedSize(LENGTH_BYTES + n) != plain.size) throw SyncException("A record of a wrong length")
        for (i in LENGTH_BYTES + n until plain.size) if (plain[i] != 0.toByte()) throw SyncException("A record not padded with zeros")
        return plain.copyOfRange(LENGTH_BYTES, LENGTH_BYTES + n)
    }

    private fun associatedData(place: RecordPlace): ByteArray =
        "pageboard-sync/$PROTOCOL_VERSION/mailbox-record|${mailbox.id}|${place.label}".encodeToByteArray()

    public companion object {
        /** The smallest record before its encryption: 1 KiB. */
        public const val MIN_PADDED: Int = 1024

        /** The largest record before its encryption: 1 MiB. */
        public const val MAX_PADDED: Int = 1024 * 1024

        private const val LENGTH_BYTES = 4

        /** The nonce (12 bytes) and the tag (16 bytes) of AES-GCM. */
        public const val OVERHEAD: Int = 12 + 16

        /** The largest record as the store keeps it. */
        public const val MAX_RECORD: Int = MAX_PADDED + OVERHEAD

        /** The largest payload of a record. */
        public const val MAX_PAYLOAD: Int = MAX_PADDED - LENGTH_BYTES

        /** The power of two from [MIN_PADDED] that holds [size] bytes. */
        internal fun paddedSize(size: Int): Int {
            var padded = MIN_PADDED
            while (padded < size) padded = padded shl 1
            return padded
        }
    }
}
