package io.github.valerioisufi.pageboard.sync.ui

import io.github.valerioisufi.pageboard.platform.SecureStore
import io.github.valerioisufi.pageboard.store.InMemoryKeyValueStorage
import io.github.valerioisufi.pageboard.store.KeyValueDocumentStore
import io.github.valerioisufi.pageboard.store.OpenDocuments
import io.github.valerioisufi.pageboard.sync.InternetSync
import io.github.valerioisufi.pageboard.sync.StoreIdentity
import io.github.valerioisufi.pageboard.sync.NetworkReport
import io.github.valerioisufi.pageboard.sync.SyncEngine
import io.github.valerioisufi.pageboard.sync.SyncNetwork
import io.github.valerioisufi.pageboard.sync.iroh.IrohInternet
import io.github.valerioisufi.pageboard.sync.iroh.IrohTransport
import io.github.valerioisufi.pageboard.sync.lan.LanDiscovery
import io.github.valerioisufi.pageboard.sync.lan.LanService
import io.github.valerioisufi.pageboard.sync.protocol.DeviceIdentity
import io.github.valerioisufi.pageboard.sync.protocol.ExperimentalSyncApi
import io.github.valerioisufi.pageboard.sync.protocol.Invitation
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking

/** The collaboration over the internet: started, changed and stopped as the user turns it on. */
class CollaborationInternetTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** A network recording what it is asked. */
    private class FakeNetwork(val relay: String, val token: String) : SyncNetwork {
        val calls = mutableListOf<String>()
        override suspend fun start() { calls += "start" }
        override suspend fun join(invitation: Invitation) { calls += "join ${invitation.documentId}" }
        override suspend fun refresh(networkChanged: Boolean) { calls += "refresh $networkChanged" }
        override suspend fun stop() { calls += "stop" }
    }

    private class FakeInternet : InternetSync {
        val networks = mutableListOf<FakeNetwork>()
        override val isAvailable: Boolean = true
        override fun network(engine: SyncEngine, scope: CoroutineScope, relay: String, token: String): SyncNetwork =
            FakeNetwork(relay, token).also { networks += it }
    }

    private object NoDiscovery : LanDiscovery {
        override suspend fun advertise(name: String, port: Int, attributes: Map<String, String>) = Unit
        override val services: Flow<List<LanService>> = MutableStateFlow(emptyList())
        override fun close() = Unit
    }

    private suspend fun collaboration(internet: InternetSync): Collaboration {
        val store = KeyValueDocumentStore(InMemoryKeyValueStorage(), scope = scope)
        val identity = StoreIdentity.of(store) { DeviceIdentity.generate() }
        return Collaboration(OpenDocuments(store, Dispatchers.Default.limitedParallelism(1), scope), NoDiscovery, { "Shared" }, scope, identity = identity, internet = internet)
    }

    @BeforeTest
    @AfterTest
    fun forgetTheSettings() {
        SecureStore.write(InternetSettingsStore.SECRET_NAME, null)
    }

    @Test
    fun theInternetFollowsTheChoiceOfTheUser() = runBlocking {
        val internet = FakeInternet()
        val collaboration = collaboration(internet)
        assertTrue(collaboration.isInternetAvailable)
        assertFalse(collaboration.internetSettings.value.enabled)
        // Turned off: only the local network
        collaboration.start()
        assertTrue(internet.networks.isEmpty())

        collaboration.setInternet(InternetSettings(enabled = true, relay = "relay.example.com", token = "secret"))
        val first = internet.networks.single()
        assertEquals("relay.example.com" to "secret", first.relay to first.token)
        assertEquals(listOf("start"), first.calls)

        // Joining and coming back to the foreground: over the internet too
        val document = collaboration.engine.invite("doc", "Lab")!!
        collaboration.join(document.toLink())
        collaboration.refresh()
        assertEquals(listOf("start", "join doc", "refresh true"), first.calls)

        // Another relay: the network starts again with it
        collaboration.setInternet(InternetSettings(enabled = true, relay = "other.example.com"))
        assertEquals("stop", first.calls.last())
        assertEquals("other.example.com", internet.networks.last().relay)

        // Turned off, then the settings of the next start
        collaboration.setInternet(InternetSettings(enabled = false, relay = "other.example.com"))
        assertEquals("stop", internet.networks.last().calls.last())
        assertEquals(2, internet.networks.size)
        collaboration.stop()
        assertEquals(InternetSettings(enabled = false, relay = "other.example.com"), collaboration(FakeInternet()).internetSettings.value)
        scope.cancel()
    }

    @Test
    fun turnedOnItStartsWithTheCollaboration() = runBlocking {
        collaboration(FakeInternet()).setInternet(InternetSettings(enabled = true))
        val internet = FakeInternet()
        val collaboration = collaboration(internet)
        collaboration.start()
        assertEquals(listOf("start"), assertNotNull(internet.networks.singleOrNull()).calls)
        collaboration.stop()
        assertEquals("stop", internet.networks.single().calls.last())
        scope.cancel()
    }

    @OptIn(ExperimentalSyncApi::class)
    @Test
    fun setInternetStartsWhenOnlyASharedFolderExistsAndCheckReportsDiagnostics() = runBlocking {
        val internet = FakeInternet()
        val store = KeyValueDocumentStore(InMemoryKeyValueStorage(), scope = scope)
        val identity = StoreIdentity.of(store) { DeviceIdentity.generate() }
        val collaboration = Collaboration(
            OpenDocuments(store, Dispatchers.Default.limitedParallelism(1), scope),
            NoDiscovery,
            { "Shared" },
            scope,
            identity = identity,
            internet = object : InternetSync by internet {
                override fun network(engine: SyncEngine, scope: CoroutineScope, relay: String, token: String): SyncNetwork {
                    val recorded = FakeNetwork(relay, token).also { internet.networks += it }
                    return object : SyncNetwork {
                        override suspend fun start() = recorded.start()
                        override suspend fun join(invitation: Invitation) = recorded.join(invitation)
                        override suspend fun refresh(networkChanged: Boolean) = recorded.refresh(networkChanged)
                        override suspend fun stop() = recorded.stop()
                        override suspend fun report(): NetworkReport = NetworkReport(listOf("https://relay.example.org"), listOf("IPv4"), emptyList())
                    }
                }
            }
        )
        assertTrue(store.createFolder("Course", null))
        val folderId = store.folders.first().single().id
        assertNotNull(collaboration.shareFolder(folderId, "Course"))
        assertTrue(collaboration.hasSharedDocuments())
        collaboration.setInternet(InternetSettings(enabled = true, relay = "https://relay.example.org"))
        assertEquals(1, internet.networks.size, "internet starts when only a shared space exists")

        val report = collaboration.check()
        assertTrue(report.started)
        assertEquals(listOf("https://relay.example.org"), report.internet?.check?.relays)
        collaboration.stop()
        scope.cancel()
    }

    @OptIn(ExperimentalSyncApi::class)
    @Test
    fun unifiedIrohSyncFallsBackToLanWhenRelayFailsAndRecoversWhenInternetIsDisabled() = runBlocking {
        if (!IrohTransport.isAvailable) return@runBlocking
        val collaboration = collaboration(IrohInternet)
        assertTrue(collaboration.start())
        assertTrue(assertNotNull(collaboration.check().lan).listening, "LAN sync must listen initially")

        // Enabling an invalid relay must not leave unified LAN sync dead
        collaboration.setInternet(InternetSettings(enabled = true, relay = "http://[::1"))
        val duringInvalidRelay = collaboration.check()
        assertTrue(duringInvalidRelay.started)
        assertTrue(assertNotNull(duringInvalidRelay.lan).listening, "LAN sync must fall back to listening when relay config fails")

        // Turning internet back off keeps LAN listening cleanly
        collaboration.setInternet(InternetSettings(enabled = false, relay = "http://[::1"))
        val afterDisable = collaboration.check()
        assertTrue(afterDisable.started)
        assertTrue(assertNotNull(afterDisable.lan).listening, "LAN sync must keep listening after disabling internet")

        collaboration.stop()
        scope.cancel()
    }
}
