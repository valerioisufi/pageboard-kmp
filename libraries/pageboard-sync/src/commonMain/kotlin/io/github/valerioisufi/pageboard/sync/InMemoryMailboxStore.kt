package io.github.valerioisufi.pageboard.sync

import io.github.valerioisufi.pageboard.platform.Sha256
import io.github.valerioisufi.pageboard.platform.currentTimeMillis
import io.github.valerioisufi.pageboard.sync.protocol.DeviceIdentity
import io.github.valerioisufi.pageboard.sync.protocol.ExperimentalSyncApi
import io.github.valerioisufi.pageboard.sync.protocol.RecordSeal
import io.github.valerioisufi.pageboard.sync.protocol.SyncException
import kotlin.random.Random
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * A [MailboxStore] in memory (GRASP Pure Fabrication): the tests, honest or not ([dishonesty]),
 * and an application trying the store without a service. It keeps the mailboxes by the SHA-256 of
 * their capability, as the store service does, the retention, the quotas, access policies, and the
 * readers' acknowledgments.
 *
 * @param retentionMs how long a record of a log is kept at most, and a mailbox not written.
 * @param maxBytes the bytes a mailbox holds at most.
 * @param maxReaders the readers of a mailbox at most: a new one beyond is not kept.
 */
@ExperimentalSyncApi
public class InMemoryMailboxStore(
    private val retentionMs: Long = 30L * 24 * 60 * 60 * 1000,
    maxRecords: Int = 20_000,
    private val maxBytes: Long = 64L * 1024 * 1024,
    private val maxReaders: Int = 64,
    private val clock: () -> Long = ::currentTimeMillis
) : MailboxStore {
    /** What a store not to be trusted does (see `docs/plans/store-and-forward-relay.md`, "The store is not trusted"). */
    public enum class Dishonesty {
        /** Every second record left is dropped. */
        DROPPING,

        /** The records left are held back until [release]. */
        DELAYING,

        /** The records held are given again, at new positions, at each fetch. */
        REPLAYING,

        /** The records of each answer come in the reverse order. */
        REORDERING,

        /** Random bytes and records of other mailboxes are given among the others. */
        INVENTING
    }

    /** The records a mailbox holds at most (its log and its slots). */
    public var maxRecords: Int = maxRecords

    /** What this store does that an honest one does not. */
    public var dishonesty: Set<Dishonesty> = emptySet()

    /** Whether a device can open a session now. */
    public var reachable: Boolean = true

    private class Record(val position: Long, val slot: String?, val bytes: ByteArray, val at: Long, var held: Boolean)

    private class Mailbox {
        val records = mutableListOf<Record>()
        var next = 1L
        var dropped = 0L
        var writtenAt = 0L
        var putCount = 0L
        var minReaders = 2
        var policyVersion = 0L
        var ownerHash: String? = null
        var writers: Set<String> = emptySet()
        var members: Set<String> = emptySet()
        var slotOwners: Map<String, String> = emptyMap()
        val readers = mutableMapOf<String, Pair<Long, Long>>()
    }

    private val mutex = Mutex()
    private val mailboxes = mutableMapOf<String, Mailbox>()
    private val random = Random(7)

    /** The sessions opened so far. */
    public var sessions: Int = 0
        private set

    /** The records left so far, in every mailbox. */
    public var recordsPut: Int = 0
        private set

    /** The records the store holds now, in every mailbox. */
    public suspend fun recordCount(): Int = mutex.withLock {
        expire()
        mailboxes.values.sumOf { it.records.size }
    }

    /** The records of the logs the store holds now, in every mailbox (the slots aside). */
    public suspend fun logRecordCount(): Int = mutex.withLock {
        expire()
        mailboxes.values.sumOf { box -> box.records.count { it.slot == null } }
    }

    /** The mailboxes the store holds now (their identifiers). */
    public suspend fun mailboxIds(): Set<String> = mutex.withLock {
        expire()
        mailboxes.keys.toSet()
    }

    /** Gives the records held back ([Dishonesty.DELAYING]). */
    public suspend fun release(): Unit = mutex.withLock { mailboxes.values.forEach { box -> box.records.forEach { it.held = false } } }

    /** Drops every record of every log, as if they had expired. */
    public suspend fun dropLogs(): Unit = mutex.withLock {
        for (box in mailboxes.values) {
            box.records.filter { it.slot == null }.maxOfOrNull { it.position }?.let { box.dropped = maxOf(box.dropped, it) }
            box.records.removeAll { it.slot == null }
        }
    }

    override suspend fun open(): MailboxSession {
        if (!reachable) throw SyncException("The store is not reachable")
        mutex.withLock { sessions++ }
        return Session()
    }

    private fun idOf(capability: ByteArray): String {
        if (capability.size != CAPABILITY_SIZE) throw SyncException("Not a capability")
        return Sha256.of(capability)
    }

    /** Drops what is older than the retention (under [mutex]). */
    private fun expire() {
        val before = clock() - retentionMs
        val iterator = mailboxes.entries.iterator()
        while (iterator.hasNext()) {
            val box = iterator.next().value
            if (box.writtenAt < before) {
                iterator.remove()
                continue
            }
            val expired = box.records.filter { it.slot == null && it.at < before }
            if (expired.isEmpty()) continue
            box.dropped = maxOf(box.dropped, expired.maxOf { it.position })
            box.records.removeAll { it.slot == null && it.at < before }
        }
    }

    /** Drops the records of the log every expected reader of [box] took (under [mutex]): readers silent for retention forgotten first. */
    private fun dropAcknowledged(box: Mailbox) {
        val now = clock()
        var expiredReaders = 0
        val it = box.readers.entries.iterator()
        while (it.hasNext()) {
            if (now - it.next().value.second > retentionMs) {
                it.remove()
                expiredReaders++
            }
        }
        if (expiredReaders > 0) {
            box.minReaders = (box.minReaders - expiredReaders).coerceAtLeast(1)
        }
        if (box.readers.size < box.minReaders) return
        val taken = box.readers.values.minOf { it.first }
        val dropped = box.records.filter { it.slot == null && it.position <= taken }
        if (dropped.isEmpty()) return
        box.dropped = maxOf(box.dropped, dropped.maxOf { it.position })
        box.records.removeAll { it.slot == null && it.position <= taken }
    }

    private inner class Session : MailboxSession {
        private var closed = false

        private fun check() {
            if (closed || !reachable) throw SyncException("The session is over")
        }

        override suspend fun setPolicy(capability: ByteArray, policy: MailboxPolicy): Boolean = mutex.withLock {
            check()
            val id = idOf(capability)
            if (policy.baseCapability.size != CAPABILITY_SIZE || policy.version <= 0L) return@withLock false
            val capHex = capability.joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }
            if (Sha256.of(policy.baseCapability + policy.owner.encodeToByteArray()) != capHex) return@withLock false
            val payload = MailboxPolicy.canonicalPayload(
                capability, policy.version, policy.owner, policy.writers, policy.memberHashes, policy.slotOwners
            )
            if (!DeviceIdentity.verify(policy.owner, payload, policy.signature)) return@withLock false

            expire()
            val ownerHash = Sha256.of(policy.owner.encodeToByteArray())
            val existing = mailboxes[id]
            if (existing != null) {
                if (existing.ownerHash != null && existing.ownerHash != ownerHash) return@withLock false
                if (policy.version <= existing.policyVersion) return@withLock false
            }
            val box = mailboxes.getOrPut(id) { Mailbox().apply { writtenAt = clock() } }
            box.ownerHash = ownerHash
            box.policyVersion = policy.version
            box.writers = policy.writers.toSet()
            box.members = policy.memberHashes.toSet()
            box.slotOwners = policy.slotOwners.toMap()
            box.minReaders = box.members.size.coerceAtLeast(1)
            box.readers.keys.retainAll(box.members)
            true
        }

        override suspend fun put(capability: ByteArray, slot: String?, records: List<ByteArray>): PutResult =
            put(capability, slot, records, auth = null)

        override suspend fun put(capability: ByteArray, slot: String?, records: List<ByteArray>, auth: MailboxAuth?): PutResult = mutex.withLock {
            check()
            val id = idOf(capability)
            if (records.any { it.size > RecordSeal.MAX_RECORD }) return@withLock PutResult.Refused("A record too large")
            if (slot != null && records.size != 1) return@withLock PutResult.Refused("One record in a slot")
            val callerHash = auth?.let {
                val payload = MailboxAuth.putPayload(capability, slot, records)
                if (!DeviceIdentity.verify(it.publicKey, payload, it.signature)) {
                    return@withLock PutResult.Refused("invalid signature")
                }
                Sha256.of(it.publicKey.encodeToByteArray())
            }
            expire()
            val box = mailboxes.getOrPut(id) { Mailbox() }
            if (box.policyVersion > 0L) {
                val caller = callerHash ?: return@withLock PutResult.Refused("unauthorized")
                if (slot != null) {
                    val slotOwner = box.slotOwners[slot]
                    if (slotOwner != null) {
                        if (slotOwner != caller) return@withLock PutResult.Refused("slot not owned")
                    } else if (caller !in box.writers) {
                        return@withLock PutResult.Refused("not a writer")
                    }
                } else if (caller !in box.writers) {
                    return@withLock PutResult.Refused("not a writer")
                }
            }
            val replaced = slot?.let { name -> box.records.filter { it.slot == name } }.orEmpty()
            val count = box.records.size - replaced.size + records.size
            val total = box.records.sumOf { it.bytes.size.toLong() } - replaced.sumOf { it.bytes.size.toLong() } + records.sumOf { it.size.toLong() }
            if (count > maxRecords || total > maxBytes) return@withLock PutResult.Full
            if (slot != null) box.records.removeAll { it.slot == slot }
            val now = clock()
            box.writtenAt = now
            val positions = records.map { bytes ->
                val position = box.next++
                box.putCount++
                recordsPut++
                val dropped = Dishonesty.DROPPING in dishonesty && box.putCount % 2 == 0L
                if (!dropped) box.records += Record(position, slot, bytes.copyOf(), now, held = Dishonesty.DELAYING in dishonesty)
                position
            }
            PutResult.Stored(positions)
        }

        override suspend fun fetch(capability: ByteArray, after: Long, maxBytes: Int): FetchedRecords = mutex.withLock {
            check()
            val id = idOf(capability)
            expire()
            val box = mailboxes[id] ?: return@withLock FetchedRecords(1, 0, emptyList())
            val now = clock()
            if (Dishonesty.REPLAYING in dishonesty) {
                for (record in box.records.filter { !it.held && it.position <= after }) {
                    box.records += Record(box.next++, record.slot, record.bytes, now, held = false)
                }
            }
            if (Dishonesty.INVENTING in dishonesty) {
                box.records += Record(box.next++, null, random.nextBytes(RecordSeal.MIN_PADDED + RecordSeal.OVERHEAD), now, held = false)
                val other = mailboxes.values.firstOrNull { it !== box && it.records.isNotEmpty() }?.records?.first()
                if (other != null) box.records += Record(box.next++, other.slot, other.bytes, now, held = false)
            }
            val answer = mutableListOf<StoredRecord>()
            var size = 0L
            for (record in box.records.sortedBy { it.position }) {
                if (record.position <= after || record.held) continue
                if (answer.isNotEmpty() && size + record.bytes.size > maxBytes) break
                answer += StoredRecord(record.position, record.slot, record.bytes.copyOf())
                size += record.bytes.size
            }
            if (Dishonesty.REORDERING in dishonesty) answer.reverse()
            FetchedRecords(box.dropped + 1, box.next - 1, answer)
        }

        override suspend fun ack(capability: ByteArray, reader: ByteArray, position: Long): Unit =
            ack(capability, reader, position, auth = null, minReaders = null)

        override suspend fun ack(capability: ByteArray, reader: ByteArray, position: Long, auth: MailboxAuth?, minReaders: Int?): Unit = mutex.withLock {
            check()
            val id = idOf(capability)
            if (reader.size != READER_SIZE) throw SyncException("Not a reader")
            val callerHash = auth?.let {
                val payload = MailboxAuth.ackPayload(capability, reader, position)
                if (!DeviceIdentity.verify(it.publicKey, payload, it.signature)) return@withLock
                Sha256.of(it.publicKey.encodeToByteArray())
            }
            val box = mailboxes[id] ?: return@withLock
            val readerKey = if (box.policyVersion > 0L) {
                val caller = callerHash ?: return@withLock
                if (caller !in box.members) return@withLock
                caller
            } else {
                if (minReaders != null && minReaders.coerceIn(2, maxReaders) > box.minReaders) {
                    box.minReaders = minReaders.coerceIn(2, maxReaders)
                }
                Sha256.of(reader)
            }
            if (readerKey !in box.readers && box.readers.size >= maxReaders) return@withLock
            val before = box.readers[readerKey]?.first ?: 0L
            box.readers[readerKey] = maxOf(before, minOf(position, box.next - 1)) to clock()
            dropAcknowledged(box)
        }

        override suspend fun close() {
            closed = true
        }
    }

    private companion object {
        const val CAPABILITY_SIZE = 32
        const val READER_SIZE = 16
    }
}
