package io.github.valerioisufi.pageboard.sync

import io.github.valerioisufi.pageboard.platform.Sha256
import io.github.valerioisufi.pageboard.sync.protocol.DeviceIdentity
import io.github.valerioisufi.pageboard.sync.protocol.ExperimentalSyncApi

/**
 * Per-request device signature proving membership or slot ownership for a [MailboxStore] `put`
 * or `ack` call when an owner [MailboxPolicy] is active on the mailbox.
 */
@ExperimentalSyncApi
public class MailboxAuth(public val publicKey: String, public val signature: ByteArray) {
    public companion object {
        /** Signs a `put` request for [capability], optional [slot], and [records] with [identity]. */
        public fun signPut(identity: DeviceIdentity, capability: ByteArray, slot: String?, records: List<ByteArray>): MailboxAuth =
            MailboxAuth(identity.publicKey, identity.sign(putPayload(capability, slot, records)))

        /** Signs an `ack` request for [capability], [reader], and [position] with [identity]. */
        public fun signAck(identity: DeviceIdentity, capability: ByteArray, reader: ByteArray, position: Long): MailboxAuth =
            MailboxAuth(identity.publicKey, identity.sign(ackPayload(capability, reader, position)))

        /** Canonical domain-separated bytes signed for a `put` operation. */
        public fun putPayload(capability: ByteArray, slot: String?, records: List<ByteArray>): ByteArray {
            val mailboxIdHex = Sha256.of(capability)
            val recordsHash = Sha256().apply {
                for (record in records) {
                    val len = record.size
                    update(byteArrayOf((len ushr 24).toByte(), (len ushr 16).toByte(), (len ushr 8).toByte(), len.toByte()))
                    update(record)
                }
            }.digestHex()
            return "pageboard-mailbox-put-v1|$mailboxIdHex|${slot.orEmpty()}|$recordsHash".encodeToByteArray()
        }

        /** Canonical domain-separated bytes signed for an `ack` operation. */
        public fun ackPayload(capability: ByteArray, reader: ByteArray, position: Long): ByteArray {
            val mailboxIdHex = Sha256.of(capability)
            val readerHex = reader.joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }
            return "pageboard-mailbox-ack-v1|$mailboxIdHex|$readerHex|$position".encodeToByteArray()
        }
    }
}

/**
 * Owner-signed access policy for a mailbox: restricts log/unowned-slot writes to SHA-256 hashes of
 * [writers], restricts `ack` watermarks to [memberHashes], and binds protected slots in [slotOwners].
 */
@ExperimentalSyncApi
public class MailboxPolicy(
    public val baseCapability: ByteArray,
    public val version: Long,
    public val owner: String,
    public val writers: List<String>,
    public val memberHashes: List<String>,
    public val slotOwners: Map<String, String>,
    public val signature: ByteArray
) {
    public companion object {
        /** Builds and signs a [MailboxPolicy] for [capability] using the group owner's [identity]. */
        public fun sign(
            identity: DeviceIdentity,
            capability: ByteArray,
            baseCapability: ByteArray,
            version: Long,
            writers: List<String>,
            memberHashes: List<String>,
            slotOwners: Map<String, String>
        ): MailboxPolicy {
            require(version > 0L) { "Policy version must be positive" }
            val payload = canonicalPayload(capability, version, identity.publicKey, writers, memberHashes, slotOwners)
            return MailboxPolicy(baseCapability.copyOf(), version, identity.publicKey, writers, memberHashes, slotOwners, identity.sign(payload))
        }

        /** Canonical domain-separated bytes signed by the mailbox owner for a policy frame. */
        public fun canonicalPayload(
            capability: ByteArray,
            version: Long,
            owner: String,
            writers: List<String>,
            memberHashes: List<String>,
            slotOwners: Map<String, String>
        ): ByteArray {
            val mailboxIdHex = Sha256.of(capability)
            val writersCsv = writers.distinct().sorted().joinToString(",")
            val membersCsv = memberHashes.distinct().sorted().joinToString(",")
            val slotsCsv = slotOwners.entries.sortedBy { it.key }.joinToString(",") { "${it.key}=${it.value}" }
            return "pageboard-mailbox-policy-v1|$mailboxIdHex|$version|$owner|$writersCsv|$membersCsv|$slotsCsv".encodeToByteArray()
        }
    }
}

/**
 * A store of the changes kept for the devices offline (GRASP Protected Variations, Polymorphism;
 * see `docs/plans/store-and-forward-relay.md`): records left in the mailboxes and fetched from
 * them, unread. A mailbox is opened by its capability
 * ([io.github.valerioisufi.pageboard.sync.protocol.MailboxKey.capability]); it holds a log of
 * records appended and slots, one record each, the latest replacing the one before. The store
 * gives each record a position (1, 2, 3…, in the order it took them; a slot written takes a new
 * one).
 *
 * The store is not trusted: what it gives is checked by the device ([SyncEngine.visit]), which
 * never takes what a connection would refuse.
 */
@ExperimentalSyncApi
public interface MailboxStore {
    /**
     * A session with the store, for one visit; closed by the caller.
     *
     * @throws io.github.valerioisufi.pageboard.sync.protocol.SyncException when the store cannot
     *   be reached, or refuses this device.
     */
    public suspend fun open(): MailboxSession
}

/**
 * A session with a [MailboxStore]. Every call may throw a
 * [io.github.valerioisufi.pageboard.sync.protocol.SyncException]: the store lost, or not keeping
 * to its protocol; the session is over then.
 */
@ExperimentalSyncApi
public interface MailboxSession {
    /**
     * Leaves [records] in the mailbox of [capability]: appended to its log when [slot] is `null`,
     * else the one record of the slot [slot] (an identifier, see
     * [io.github.valerioisufi.pageboard.sync.protocol.MailboxKey.slot]), in place of the one there.
     */
    public suspend fun put(capability: ByteArray, slot: String?, records: List<ByteArray>): PutResult

    /**
     * Leaves [records] with optional device signature [auth] authorizing writer/slot permissions
     * when a mailbox policy is active.
     */
    public suspend fun put(capability: ByteArray, slot: String?, records: List<ByteArray>, auth: MailboxAuth?): PutResult =
        put(capability, slot, records)

    /**
     * The records of the mailbox of [capability] after the position [after], in the log or written
     * in a slot since, [maxBytes] of them at most (one record at least, when there is one).
     */
    public suspend fun fetch(capability: ByteArray, after: Long, maxBytes: Int): FetchedRecords

    /**
     * Says that [reader] (16 random bytes kept by the device for this mailbox) took everything of
     * the log of the mailbox of [capability] up to [position]: the store drops a record once every
     * reader of its mailbox took it.
     */
    public suspend fun ack(capability: ByteArray, reader: ByteArray, position: Long)

    /**
     * Sends an `ack` with optional device signature [auth] and expected active member count [minReaders].
     */
    public suspend fun ack(
        capability: ByteArray,
        reader: ByteArray,
        position: Long,
        auth: MailboxAuth?,
        minReaders: Int? = null
    ): Unit = ack(capability, reader, position)

    /**
     * Publishes an owner-signed access [policy] for the mailbox of [capability]. Returns `true`
     * when accepted by the store or `false` when refused.
     */
    public suspend fun setPolicy(capability: ByteArray, policy: MailboxPolicy): Boolean = true

    /** Ends the session. */
    public suspend fun close()
}

/** What a store answers to [MailboxSession.put]. */
@ExperimentalSyncApi
public sealed class PutResult {
    /** Kept, at [positions] (one for each record, in their order). */
    public class Stored(public val positions: List<Long>) : PutResult()

    /** The mailbox holds what it may: the records are left at a later visit. */
    public data object Full : PutResult()

    /** Not kept, for [reason] (the store as a whole full, a rate exceeded, a record too large...). */
    public class Refused(public val reason: String) : PutResult()
}

/**
 * What a store answers to [MailboxSession.fetch]: [records], and the positions the mailbox holds
 * from ([oldest]: the ones before were dropped, expired or taken by every reader) up to
 * ([latest]).
 */
@ExperimentalSyncApi
public class FetchedRecords(public val oldest: Long, public val latest: Long, public val records: List<StoredRecord>)

/** A record of a mailbox at [position], of the log (`null` [slot]) or of the slot [slot]. */
@ExperimentalSyncApi
public class StoredRecord(public val position: Long, public val slot: String?, public val bytes: ByteArray)
