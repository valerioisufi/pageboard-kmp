package io.github.valerioisufi.pageboard.sync

import io.github.valerioisufi.pageboard.sync.protocol.ExperimentalSyncApi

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
