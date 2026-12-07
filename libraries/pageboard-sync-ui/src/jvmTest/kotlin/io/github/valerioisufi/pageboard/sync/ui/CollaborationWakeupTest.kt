package io.github.valerioisufi.pageboard.sync.ui

import io.github.valerioisufi.pageboard.platform.SecureStore
import io.github.valerioisufi.pageboard.store.InMemoryKeyValueStorage
import io.github.valerioisufi.pageboard.store.KeyValueDocumentStore
import io.github.valerioisufi.pageboard.store.OpenDocuments
import io.github.valerioisufi.pageboard.sync.FetchedRecords
import io.github.valerioisufi.pageboard.sync.InternetSync
import io.github.valerioisufi.pageboard.sync.MailboxSession
import io.github.valerioisufi.pageboard.sync.MailboxStore
import io.github.valerioisufi.pageboard.sync.PutResult
import io.github.valerioisufi.pageboard.sync.StoreIdentity
import io.github.valerioisufi.pageboard.sync.StoredRecord
import io.github.valerioisufi.pageboard.sync.SyncEngine
import io.github.valerioisufi.pageboard.sync.SyncNetwork
import io.github.valerioisufi.pageboard.sync.SyncTokenProvider
import io.github.valerioisufi.pageboard.sync.lan.LanDiscovery
import io.github.valerioisufi.pageboard.sync.lan.LanService
import io.github.valerioisufi.pageboard.sync.protocol.DeviceIdentity
import io.github.valerioisufi.pageboard.sync.protocol.ExperimentalSyncApi
import io.github.valerioisufi.pageboard.sync.protocol.Invitation
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking

@OptIn(ExperimentalSyncApi::class)
class CollaborationWakeupTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private object NoDiscovery : LanDiscovery {
        override suspend fun advertise(name: String, port: Int, attributes: Map<String, String>) = Unit
        override val services: Flow<List<LanService>> = MutableStateFlow(emptyList())
        override fun close() = Unit
    }

    @BeforeTest
    @AfterTest
    fun cleanSettings() {
        SecureStore.write(InternetSettingsStore.SECRET_NAME, null)
    }

    @Test
    fun collaborationSuppliesTokenProviderListsOpaqueMailboxIdsAndRunsWakeupSync() = runBlocking {
        val seenRelayProviders = mutableListOf<SyncTokenProvider?>()
        val seenMailboxProviders = mutableListOf<SyncTokenProvider?>()
        var failNextFetch = false

        val storeStub = object : MailboxStore {
            override suspend fun open(): MailboxSession = object : MailboxSession {
                override suspend fun put(capability: ByteArray, slot: String?, records: List<ByteArray>): PutResult =
                    PutResult.Stored(records.indices.map { (it + 1).toLong() })

                override suspend fun fetch(capability: ByteArray, after: Long, maxBytes: Int): FetchedRecords {
                    if (failNextFetch) throw IllegalStateException("offline")
                    return FetchedRecords(1L, 0L, emptyList<StoredRecord>())
                }

                override suspend fun ack(capability: ByteArray, reader: ByteArray, position: Long) = Unit
                override suspend fun close() = Unit
            }
        }

        val internet = object : InternetSync {
            override val isAvailable: Boolean = true
            override fun network(engine: SyncEngine, scope: CoroutineScope, relay: String, token: String): SyncNetwork =
                network(engine, scope, relay, token, null)

            override fun network(
                engine: SyncEngine,
                scope: CoroutineScope,
                relay: String,
                token: String,
                tokenProvider: SyncTokenProvider?
            ): SyncNetwork {
                seenRelayProviders += tokenProvider
                return object : SyncNetwork {
                    override suspend fun start() = Unit
                    override suspend fun join(invitation: Invitation) = Unit
                    override suspend fun refresh(networkChanged: Boolean) = Unit
                    override suspend fun stop() = Unit
                }
            }

            override fun mailboxStore(
                scope: CoroutineScope,
                relay: String,
                token: String,
                store: String,
                tokenProvider: SyncTokenProvider?
            ): MailboxStore {
                seenMailboxProviders += tokenProvider
                return storeStub
            }
        }

        val store = KeyValueDocumentStore(InMemoryKeyValueStorage(), scope = scope)
        val identity = StoreIdentity.of(store) { DeviceIdentity.generate() }
        val collaboration = Collaboration(
            OpenDocuments(store, Dispatchers.Default.limitedParallelism(1), scope),
            NoDiscovery,
            { "Shared" },
            scope,
            identity = identity,
            internet = internet
        )

        val provider = SyncTokenProvider { aud -> "jwt-for-$aud" }
        collaboration.setTokenProvider(provider)
        assertEquals(WakeupOutcome.FAILED, collaboration.syncMailboxNow(), "disabled internet reports FAILED")

        val doc = store.createDocument("Wakeup Note")
        assertNotNull(collaboration.share(doc.id, "Wakeup Note"))
        val mailboxIds = collaboration.activeMailboxIds()
        assertEquals(1, mailboxIds.size)
        val id = mailboxIds.single()
        assertEquals(64, id.length)
        assertTrue(id.all { it in '0'..'9' || it in 'a'..'f' }, "expected 64-hex opaque mailbox id, got $id")

        collaboration.setInternet(InternetSettings(enabled = true, relay = "https://relay.example.com", store = "store-ep"))
        assertEquals(provider, seenRelayProviders.single())
        assertEquals(provider, seenMailboxProviders.single())

        assertEquals(WakeupOutcome.NO_DATA, collaboration.syncMailboxNow())

        failNextFetch = true
        assertEquals(WakeupOutcome.FAILED, collaboration.syncMailboxNow())

        // Changing token provider restarts active internet sync cleanly
        val rotated = SyncTokenProvider { aud -> "rotated-$aud" }
        collaboration.setTokenProvider(rotated)
        assertEquals(rotated, seenRelayProviders.last())
        assertEquals(rotated, seenMailboxProviders.last())

        val membership = collaboration.engine.memberships.value[doc.id]
        assertNotNull(membership)

        collaboration.stop()
        scope.cancel()
    }
}
