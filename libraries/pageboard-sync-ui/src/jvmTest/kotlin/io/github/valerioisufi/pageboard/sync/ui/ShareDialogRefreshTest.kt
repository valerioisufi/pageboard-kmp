package io.github.valerioisufi.pageboard.sync.ui

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import io.github.valerioisufi.pageboard.platform.SecureStore
import io.github.valerioisufi.pageboard.store.InMemoryKeyValueStorage
import io.github.valerioisufi.pageboard.store.KeyValueDocumentStore
import io.github.valerioisufi.pageboard.store.OpenDocuments
import io.github.valerioisufi.pageboard.sync.InternetSync
import io.github.valerioisufi.pageboard.sync.StoreIdentity
import io.github.valerioisufi.pageboard.sync.SyncEngine
import io.github.valerioisufi.pageboard.sync.SyncNetwork
import io.github.valerioisufi.pageboard.sync.lan.LanDiscovery
import io.github.valerioisufi.pageboard.sync.lan.LanService
import io.github.valerioisufi.pageboard.sync.protocol.DeviceIdentity
import io.github.valerioisufi.pageboard.sync.protocol.ExperimentalSyncApi
import io.github.valerioisufi.pageboard.sync.protocol.Invitation
import io.github.valerioisufi.pageboard.ui.theme.PageboardTheme
import java.util.Locale
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking

/**
 * Verifies that [ShareDialog] refreshes the displayed invitation link in-place when the device
 * transport address or internet settings change while the sheet remains open.
 */
@OptIn(ExperimentalTestApi::class, ExperimentalSyncApi::class)
class ShareDialogRefreshTest {

    private object NoDiscovery : LanDiscovery {
        override suspend fun advertise(name: String, port: Int, attributes: Map<String, String>) = Unit
        override val services: Flow<List<LanService>> = MutableStateFlow(emptyList())
        override fun close() = Unit
    }

    private class RecordingInternet : InternetSync {
        override val isAvailable: Boolean = true
        override fun network(engine: SyncEngine, scope: CoroutineScope, relay: String, token: String): SyncNetwork =
            object : SyncNetwork {
                override suspend fun start() = Unit
                override suspend fun join(invitation: Invitation) = Unit
                override suspend fun refresh(networkChanged: Boolean) = Unit
                override suspend fun stop() = Unit
            }
    }

    @BeforeTest
    @AfterTest
    fun setUpAndCleanUp() {
        Locale.setDefault(Locale.US)
        SecureStore.write(InternetSettingsStore.SECRET_NAME, null)
    }

    @Test
    fun invitationLinkRefreshesInPlaceWhenTransportAddressUpdatesToRelay() = runDesktopComposeUiTest(width = 900, height = 800) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val store = KeyValueDocumentStore(InMemoryKeyValueStorage(), scope = scope)
            val identity = runBlocking { StoreIdentity.of(store) { DeviceIdentity.generate() } }
            val collaboration = Collaboration(
                OpenDocuments(store, Dispatchers.Default.limitedParallelism(1), scope),
                NoDiscovery,
                { "Shared" },
                scope,
                identity = identity,
                internet = RecordingInternet()
            )
            runBlocking {
                assertNotNull(collaboration.engine.invite("doc-1", "Notes"))
                collaboration.engine.publishAddress("iroh", "node1 10.0.2.15:5000")
            }

            setContent {
                PageboardTheme(dynamicColor = false) {
                    ShareDialog(collaboration, ShareTarget.Document("doc-1", "Notes"), onDismiss = {})
                }
            }

            waitUntil(timeoutMillis = 5_000) {
                onAllNodesWithText("10.0.2.15", substring = true).fetchSemanticsNodes().isNotEmpty()
            }

            runBlocking {
                collaboration.engine.publishAddress("iroh", "node1 https://relay.example.org/")
            }

            waitUntil(timeoutMillis = 5_000) {
                onAllNodesWithText("relay.example.org", substring = true).fetchSemanticsNodes().isNotEmpty()
            }
            onAllNodesWithText("10.0.2.15", substring = true).assertCountEquals(0)
        } finally {
            scope.cancel()
        }
    }
}
