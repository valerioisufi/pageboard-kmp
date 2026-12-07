package io.github.valerioisufi.pageboard.sync.iroh

import io.github.valerioisufi.pageboard.sync.ChannelMailboxStore
import io.github.valerioisufi.pageboard.sync.FetchedRecords
import io.github.valerioisufi.pageboard.sync.MailboxAuth
import io.github.valerioisufi.pageboard.sync.MailboxPolicy
import io.github.valerioisufi.pageboard.sync.MailboxSession
import io.github.valerioisufi.pageboard.sync.MailboxStore
import io.github.valerioisufi.pageboard.sync.PutResult
import io.github.valerioisufi.pageboard.sync.SyncTokenProvider
import io.github.valerioisufi.pageboard.sync.protocol.ExperimentalSyncApi
import io.github.valerioisufi.pageboard.sync.protocol.SyncException
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope

/**
 * The store of the changes kept for the devices offline over iroh (GRASP Polymorphism, Protected
 * Variations; see `docs/plans/store-and-forward-relay.md`): the endpoint [RelayConfig.store] of
 * [relays], reached through them with their token. Each session has an endpoint of its own, made
 * for it with a new key and closed after it, so that the store cannot link the mailboxes it reads
 * to the identifier the members and the relay know this device by. iroh checks that the endpoint
 * reached is the one named: a capability is never given to another one.
 *
 * Without the iroh bridge on this platform, or without a store in [relays], [open] fails.
 */
@ExperimentalSyncApi
public class IrohMailboxStore(
    private val scope: CoroutineScope,
    private val relays: RelayConfig,
    private val connectTimeoutMs: Long = 15_000
) : MailboxStore {
    private var tokenProvider: SyncTokenProvider? = null

    public constructor(
        scope: CoroutineScope,
        relays: RelayConfig,
        connectTimeoutMs: Long,
        tokenProvider: SyncTokenProvider?
    ) : this(scope, relays, connectTimeoutMs) {
        this.tokenProvider = tokenProvider
    }

    override suspend fun open(): MailboxSession {
        val store = relays.store?.takeIf { it.isNotBlank() } ?: throw SyncException("No store in the settings of the relay")
        val relayToken = tokenProvider?.token(SyncTokenProvider.AUDIENCE_RELAY)?.trim()?.ifEmpty { null } ?: relays.token
        val mailboxToken = tokenProvider?.token(SyncTokenProvider.AUDIENCE_MAILBOX)?.trim()?.ifEmpty { null } ?: relays.token.orEmpty()
        val transport = IrohTransport(
            scope,
            IrohSecret.generate(),
            relays.copy(token = relayToken, store = null),
            connectTimeoutMs,
            ALPN,
            tokenProvider = null
        )
        try {
            transport.start(connectTimeoutMs)
            // Its identifier and the relays it is reached through
            val address = (listOf(store.trim()) + relays.urls.filter { "://" in it }).joinToString(" ")
            val session = ChannelMailboxStore(mailboxToken, connectTimeoutMs * 2) { transport.connect(address) }.open()
            return Session(session, transport)
        } catch (e: CancellationException) {
            transport.close()
            throw e
        } catch (e: Exception) {
            transport.close()
            throw e as? SyncException ?: SyncException("The store is not reachable", e)
        }
    }

    /** A session, its endpoint closed with it. */
    private class Session(private val session: MailboxSession, private val transport: IrohTransport) : MailboxSession {
        override suspend fun put(capability: ByteArray, slot: String?, records: List<ByteArray>): PutResult = session.put(capability, slot, records)

        override suspend fun put(capability: ByteArray, slot: String?, records: List<ByteArray>, auth: MailboxAuth?): PutResult =
            session.put(capability, slot, records, auth)

        override suspend fun fetch(capability: ByteArray, after: Long, maxBytes: Int): FetchedRecords = session.fetch(capability, after, maxBytes)

        override suspend fun ack(capability: ByteArray, reader: ByteArray, position: Long): Unit = session.ack(capability, reader, position)

        override suspend fun ack(capability: ByteArray, reader: ByteArray, position: Long, auth: MailboxAuth?, minReaders: Int?): Unit =
            session.ack(capability, reader, position, auth, minReaders)

        override suspend fun setPolicy(capability: ByteArray, policy: MailboxPolicy): Boolean = session.setPolicy(capability, policy)

        override suspend fun close() {
            try {
                session.close()
            } finally {
                transport.close()
            }
        }
    }

    public companion object {
        /** The protocol between a device and a store, apart from the version of the synchronization. */
        public const val ALPN: String = "pageboard/mailbox/1"
    }
}
