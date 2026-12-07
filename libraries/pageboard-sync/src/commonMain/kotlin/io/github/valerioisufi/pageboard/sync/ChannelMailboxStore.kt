package io.github.valerioisufi.pageboard.sync

import io.github.valerioisufi.pageboard.sync.protocol.ExperimentalSyncApi
import io.github.valerioisufi.pageboard.sync.protocol.RecordSeal
import io.github.valerioisufi.pageboard.sync.protocol.SyncChannel
import io.github.valerioisufi.pageboard.sync.protocol.SyncException
import io.github.valerioisufi.pageboard.sync.protocol.cborNestsWithin
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.cbor.ByteString
import kotlinx.serialization.cbor.Cbor

/**
 * A frame between a device and a store (`pageboard/mailbox/1`, see
 * `docs/plans/store-and-forward-relay.md`, "The protocol between a device and a store"): its kind
 * [t] and the fields of that kind, the others absent. Its format is recorded by `StoreFormatTest`,
 * whose fixtures the store reads too (`native/iroh-bridge/tests/fixtures/mailbox-frames.txt`).
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
internal class StoreFrame(
    val t: String,
    val token: String? = null,
    @ByteString val cap: ByteArray? = null,
    val slot: String? = null,
    val records: List<StoreFrameRecord>? = null,
    val positions: List<Long>? = null,
    val reason: String? = null,
    val after: Long? = null,
    val max: Long? = null,
    val oldest: Long? = null,
    val latest: Long? = null,
    @ByteString val reader: ByteArray? = null,
    val position: Long? = null,
    val key: String? = null,
    @ByteString val sig: ByteArray? = null,
    val members: Int? = null,
    @ByteString val baseCap: ByteArray? = null,
    val version: Long? = null,
    val writers: List<String>? = null,
    val memberHashes: List<String>? = null,
    val slotOwners: Map<String, String>? = null
) {
    fun encode(): ByteArray = cbor.encodeToByteArray(serializer(), this)

    companion object {
        @OptIn(ExperimentalSerializationApi::class)
        private val cbor = Cbor {
            ignoreUnknownKeys = true
            encodeDefaults = false
            useDefiniteLengthEncoding = true
        }

        /** The frame of [bytes], `null` for anything that is not one. */
        fun decode(bytes: ByteArray): StoreFrame? = try {
            if (!cborNestsWithin(bytes, 8)) null else cbor.decodeFromByteArray(serializer(), bytes)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }
}

/** A record in a frame: its bytes ([b]), its position ([p]) and its slot. */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
internal class StoreFrameRecord(@ByteString val b: ByteArray, val p: Long? = null, val slot: String? = null)

/**
 * A [MailboxStore] over any channel (GRASP Pure Fabrication, Indirection): [connect] opens a
 * channel to the store for each session, whose first frame gives [token]. What the store answers
 * is held to the protocol: a frame not understood, of another kind than asked, or larger than
 * what was asked ends the session (a [SyncException]).
 */
@ExperimentalSyncApi
public class ChannelMailboxStore(
    private val token: String,
    private val timeoutMs: Long = 30_000,
    private val connect: suspend () -> SyncChannel
) : MailboxStore {

    override suspend fun open(): MailboxSession {
        val channel = connect()
        val session = Session(channel)
        try {
            val answer = session.ask(StoreFrame("open", token = token), ANSWER_SIZE)
            if (answer.t != "done") throw SyncException("The store refused this device: ${answer.reason}")
        } catch (e: Throwable) {
            channel.close()
            throw e
        }
        return session
    }

    private inner class Session(private val channel: SyncChannel) : MailboxSession {
        private val lock = Mutex()

        suspend fun ask(frame: StoreFrame, maxSize: Int): StoreFrame = lock.withLock {
            try {
                channel.send(frame.encode())
                val bytes = withTimeoutOrNull(timeoutMs) { channel.receive(maxSize) } ?: throw SyncException("The store is gone")
                StoreFrame.decode(bytes) ?: throw SyncException("A frame of the store not understood")
            } catch (e: SyncException) {
                channel.close()
                throw e
            }
        }

        override suspend fun put(capability: ByteArray, slot: String?, records: List<ByteArray>): PutResult =
            put(capability, slot, records, auth = null)

        override suspend fun put(capability: ByteArray, slot: String?, records: List<ByteArray>, auth: MailboxAuth?): PutResult {
            val answer = ask(
                StoreFrame(
                    "put",
                    cap = capability,
                    slot = slot,
                    records = records.map { StoreFrameRecord(it) },
                    key = auth?.publicKey,
                    sig = auth?.signature
                ),
                ANSWER_SIZE
            )
            return when (answer.t) {
                "stored" -> {
                    val positions = answer.positions ?: fail()
                    if (positions.size != records.size) fail()
                    PutResult.Stored(positions)
                }
                "full" -> PutResult.Full
                "refused" -> PutResult.Refused(answer.reason.orEmpty())
                else -> fail()
            }
        }

        override suspend fun fetch(capability: ByteArray, after: Long, maxBytes: Int): FetchedRecords {
            // What was asked, with the framing of each record: no more is read
            val answer = ask(StoreFrame("fetch", cap = capability, after = after, max = maxBytes.toLong()), maxBytes + maxBytes / 8 + ANSWER_SIZE)
            if (answer.t != "records") fail()
            val records = answer.records?.map { record ->
                StoredRecord(record.p ?: fail(), record.slot, record.b.also { if (it.size > RecordSeal.MAX_RECORD) fail() })
            } ?: fail()
            return FetchedRecords(answer.oldest ?: fail(), answer.latest ?: fail(), records)
        }

        override suspend fun ack(capability: ByteArray, reader: ByteArray, position: Long): Unit =
            ack(capability, reader, position, auth = null, minReaders = null)

        override suspend fun ack(
            capability: ByteArray,
            reader: ByteArray,
            position: Long,
            auth: MailboxAuth?,
            minReaders: Int?
        ) {
            val answer = ask(
                StoreFrame(
                    "ack",
                    cap = capability,
                    reader = reader,
                    position = position,
                    key = auth?.publicKey,
                    sig = auth?.signature,
                    members = minReaders
                ),
                ANSWER_SIZE
            )
            if (answer.t != "done") fail()
        }

        override suspend fun setPolicy(capability: ByteArray, policy: MailboxPolicy): Boolean {
            val answer = ask(
                StoreFrame(
                    "policy",
                    cap = capability,
                    key = policy.owner,
                    sig = policy.signature,
                    baseCap = policy.baseCapability,
                    version = policy.version,
                    writers = policy.writers,
                    memberHashes = policy.memberHashes,
                    slotOwners = policy.slotOwners
                ),
                ANSWER_SIZE
            )
            return when (answer.t) {
                "done" -> true
                "refused" -> false
                else -> fail()
            }
        }

        override suspend fun close() {
            channel.close()
        }

        private fun fail(): Nothing {
            channel.close()
            throw SyncException("An answer of the store not of its protocol")
        }
    }

    public companion object {
        /** The answers but records at most. */
        private const val ANSWER_SIZE = 64 * 1024

        /** A frame of a device past its token at most: a put of 4 MiB of records, with their framing. */
        private const val REQUEST_SIZE = 4 * 1024 * 1024 + 64 * 1024

        /**
         * Serves [store] to the device at the other end of [channel], as the store service does
         * (the token [token] first, then its frames answered one by one): an application bringing
         * a store of its own, and the tests. A frame not of the protocol ends the session.
         */
        public suspend fun serve(store: MailboxStore, channel: SyncChannel, token: String) {
            try {
                val open = channel.receive(1024)?.let { StoreFrame.decode(it) } ?: return
                if (open.t != "open" || open.token != token) {
                    channel.send(StoreFrame("refused", reason = "token").encode())
                    return
                }
                val session = store.open()
                try {
                    channel.send(StoreFrame("done").encode())
                    while (true) {
                        val frame = channel.receive(REQUEST_SIZE)?.let { StoreFrame.decode(it) } ?: return
                        val auth = frame.key?.let { key -> frame.sig?.let { sig -> MailboxAuth(key, sig) } }
                        val reply = when (frame.t) {
                            "put" -> when (val result = session.put(frame.cap ?: return, frame.slot, frame.records?.map { it.b } ?: return, auth)) {
                                is PutResult.Stored -> StoreFrame("stored", positions = result.positions)
                                PutResult.Full -> StoreFrame("full")
                                is PutResult.Refused -> StoreFrame("refused", reason = result.reason)
                            }
                            "fetch" -> session.fetch(frame.cap ?: return, frame.after ?: return, (frame.max ?: return).coerceIn(0, 4L * 1024 * 1024).toInt()).let {
                                StoreFrame("records", records = it.records.map { r -> StoreFrameRecord(r.bytes, r.position, r.slot) }, oldest = it.oldest, latest = it.latest)
                            }
                            "ack" -> {
                                session.ack(frame.cap ?: return, frame.reader ?: return, frame.position ?: return, auth, frame.members)
                                StoreFrame("done")
                            }
                            "policy" -> {
                                val policy = MailboxPolicy(
                                    baseCapability = frame.baseCap ?: return,
                                    version = frame.version ?: return,
                                    owner = frame.key ?: return,
                                    writers = frame.writers ?: return,
                                    memberHashes = frame.memberHashes ?: return,
                                    slotOwners = frame.slotOwners ?: return,
                                    signature = frame.sig ?: return
                                )
                                if (session.setPolicy(frame.cap ?: return, policy)) StoreFrame("done") else StoreFrame("refused", reason = "policy")
                            }
                            else -> return
                        }
                        channel.send(reply.encode())
                    }
                } finally {
                    session.close()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // What the device sent ends its session only
            } finally {
                channel.close()
            }
        }
    }
}
