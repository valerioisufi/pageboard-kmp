package io.github.valerioisufi.pageboard.sync.iroh

import io.github.valerioisufi.pageboard.model.Page
import io.github.valerioisufi.pageboard.model.change.AddPage
import io.github.valerioisufi.pageboard.model.change.DocumentChange
import io.github.valerioisufi.pageboard.model.change.DocumentSession
import io.github.valerioisufi.pageboard.model.change.DocumentSnapshot
import io.github.valerioisufi.pageboard.model.change.snapshot
import io.github.valerioisufi.pageboard.store.InMemoryKeyValueStorage
import io.github.valerioisufi.pageboard.store.KeyValueDocumentStore
import io.github.valerioisufi.pageboard.store.OpenDocuments
import io.github.valerioisufi.pageboard.sync.InMemorySharedDocuments
import io.github.valerioisufi.pageboard.sync.ResourceFiles
import io.github.valerioisufi.pageboard.sync.SyncEngine
import io.github.valerioisufi.pageboard.sync.lan.LanDiscovery
import io.github.valerioisufi.pageboard.sync.lan.LanService
import io.github.valerioisufi.pageboard.sync.protocol.DeviceIdentity
import io.github.valerioisufi.pageboard.sync.protocol.ExperimentalSyncApi
import io.github.valerioisufi.pageboard.sync.protocol.Replica
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers

/**
 * A device working with the others over iroh through [IrohSync], wherever they are: it reaches
 * them at the addresses they gave. Its engine (with the addresses it learned) outlives its
 * transport, as an application going offline and back.
 */
internal class RoamingDevice(val name: String, private val scope: CoroutineScope, private val relays: RelayConfig) {
    val identity = DeviceIdentity.generate()
    val store = KeyValueDocumentStore(
        InMemoryKeyValueStorage().apply {
            set("pageboard.index", """{"replicaId":"${Replica.of(identity.publicKey)}","identitySlot":"${DeviceIdentity.DEFAULT_SLOT}"}""")
        },
        scope = scope
    )
    val documents = OpenDocuments(store, Dispatchers.Default.limitedParallelism(1), scope)
    val engine = SyncEngine(documents, InMemorySharedDocuments(), scope, { name }, NoFiles, identity = identity)
    private val secret = IrohSecret.generate()
    var sync: IrohSync? = null
        private set

    private object NoFiles : ResourceFiles {
        override fun read(path: String): ByteArray? = null
        override fun write(bytes: ByteArray, extension: String): String? = null
    }

    suspend fun goOnline() {
        sync = IrohSync(engine, IrohTransport(scope, secret, relays), scope, retryMs = 500, firstDelayMs = 0).also { it.start() }
    }

    suspend fun goOffline() {
        sync?.stop()
        engine.stop()
        sync = null
    }

    suspend fun change(documentId: String, block: (DocumentSession) -> DocumentChange?) {
        val open = assertNotNull(documents.open(documentId))
        open.edit { session -> block(session)?.let { session.submit(it) } }
        documents.close(open)
    }

    suspend fun snapshot(documentId: String): DocumentSnapshot? {
        val open = documents.open(documentId) ?: return null
        return open.edit { it.document.snapshot() }.also { documents.close(open) }
    }

    suspend fun awaitSame(documentId: String, other: RoamingDevice) {
        awaitThat("$name to have the document as ${other.name} has it", { "${describe()}; ${other.describe()}" }) {
            val mine = snapshot(documentId)
            mine != null && mine == other.snapshot(documentId)
        }
    }

    /** Waits until this device works on [documentId] with [other] directly. */
    suspend fun awaitConnected(documentId: String, other: RoamingDevice) {
        awaitThat("$name to be connected to ${other.name}", { "${describe()}; ${other.describe()}" }) {
            engine.peers.value.any { it.documentId == documentId && it.device == other.engine.device }
        }
    }

    /** What this device works with now and the connections it opened, for the message of a wait that timed out. */
    @OptIn(io.github.valerioisufi.pageboard.sync.protocol.ExperimentalSyncApi::class)
    fun describe(): String {
        val opened = sync?.measures?.value?.map {
            "${short(it.device)}: open ${it.openMs}, authorized ${it.authorizedMs}, closed ${it.closedMs}${it.error?.let { error -> ", $error" } ?: ""}"
        }
        return "${describe(name, engine)}, ${if (sync == null) "offline" else "opened $opened"}"
    }
}

/**
 * Bob and Cy join a document of Ada with her invitation (which says where she is): they learn
 * from her where the other one is and connect to each other, so that they keep working together
 * once she is gone.
 */
internal suspend fun membersReachEachOtherWithoutTheOwner(scope: CoroutineScope, relays: RelayConfig) {
    val (ada, bob, cy) = listOf("ada", "bob", "cy").map { RoamingDevice(it, scope, relays) }
    listOf(ada, bob, cy).forEach { it.goOnline() }
    val document = ada.store.createDocument("Lab")
    val invitation = assertNotNull(ada.engine.invite(document.id, "Lab"))
    assertNotNull(invitation.addresses[IrohTransport.NAME], "the invitation says where Ada is")
    for (device in listOf(bob, cy)) assertNotNull(device.sync).join(invitation)
    ada.change(document.id) { AddPage.of(Page(orderKey = it.document.orderKeyAt(1))) }
    bob.awaitSame(document.id, ada)
    cy.awaitSame(document.id, ada)

    // Bob and Cy reach each other at the addresses Ada relayed
    bob.awaitConnected(document.id, cy)
    ada.goOffline()
    bob.change(document.id) { AddPage.of(Page(orderKey = it.document.orderKeyAt(0))) }
    cy.awaitSame(document.id, bob)
    assertEquals(3, assertNotNull(cy.snapshot(document.id)).pages.size)
    listOf(bob, cy).forEach { it.goOffline() }
}

/**
 * Bob joins a document of Ada with her invitation: his connection to her is measured, its steps in
 * order, Ada named by her identity once authorized, its bytes counted; [throughRelay]: some of
 * them through the relay. Ada measures nothing: she opened no connection.
 */
@OptIn(io.github.valerioisufi.pageboard.sync.protocol.ExperimentalSyncApi::class)
internal suspend fun connectionsAreMeasured(scope: CoroutineScope, relays: RelayConfig, throughRelay: Boolean) {
    val (ada, bob) = listOf("ada", "bob").map { RoamingDevice(it, scope, relays) }
    listOf(ada, bob).forEach { it.goOnline() }
    val document = ada.store.createDocument("Lab")
    assertNotNull(bob.sync).join(assertNotNull(ada.engine.invite(document.id, "Lab")))
    ada.change(document.id) { AddPage.of(Page(orderKey = it.document.orderKeyAt(1))) }
    bob.awaitSame(document.id, ada)
    val sync = assertNotNull(bob.sync)
    // The bytes are read every 250 ms
    awaitThat("the bytes of the connection of Bob counted", { bob.describe() }) {
        sync.measures.value.any { it.authorizedMs != null && it.relaySent + it.directSent > 0 }
    }
    val measure = sync.measures.value.first { it.authorizedMs != null }
    assertEquals(document.id, measure.documentId)
    assertEquals(ada.engine.device, measure.device)
    assertNull(measure.error)
    val open = assertNotNull(measure.openMs)
    assertTrue(open <= assertNotNull(measure.authorizedMs), "open before authorized")
    assertTrue(measure.relayReceived + measure.directReceived > 0)
    if (throughRelay) assertTrue(measure.relaySent > 0 && measure.relayReceived > 0, "through the relay")
    else assertEquals(0, measure.relaySent + measure.relayReceived)
    assertTrue(assertNotNull(ada.sync).measures.value.isEmpty())
    val report = sync.report()
    assertEquals(throughRelay, report.relays.isNotEmpty())
    assertTrue(report.addressKinds.isNotEmpty(), "the loopback at least")
    listOf(ada, bob).forEach { it.goOffline() }
}

class IrohSyncControllerTest {
    @Test
    fun theConnectionsOpenedAreMeasured() = irohSyncTest { scope ->
        connectionsAreMeasured(scope, RelayConfig.NONE, throughRelay = false)
    }

    @Test
    fun theKindOfAnAddressIsToldNeverTheAddress() {
        assertEquals("IPv4 private", IrohSync.addressKind("192.168.0.76:28461"))
        assertEquals("IPv4 private", IrohSync.addressKind("10.1.2.3:1"))
        assertEquals("IPv4 private", IrohSync.addressKind("100.72.0.1:1"))
        assertEquals("IPv4 private", IrohSync.addressKind("127.0.0.1:1"))
        assertEquals("IPv4 public", IrohSync.addressKind("93.184.216.34:443"))
        assertEquals("IPv4 public", IrohSync.addressKind("172.32.0.1:1"))
        assertEquals("IPv6 private", IrohSync.addressKind("[fe80::1]:5"))
        assertEquals("IPv6 private", IrohSync.addressKind("[fd12:3456::1]:5"))
        assertEquals("IPv6 private", IrohSync.addressKind("[::1]:5"))
        assertEquals("IPv6 public", IrohSync.addressKind("[2001:db8::1]:5"))
        assertEquals("other", IrohSync.addressKind("nonsense"))
    }

    @Test
    @OptIn(io.github.valerioisufi.pageboard.sync.protocol.ExperimentalSyncApi::class)
    fun theLastMeasuresAreKept() {
        val measures = ConnectionMeasures(capacity = 3)
        val keys = (0 until 5).map { measures.start(io.github.valerioisufi.pageboard.sync.ConnectionMeasure("d$it", "doc", askedAt = it.toLong())) }
        assertEquals(listOf("d2", "d3", "d4"), measures.all.value.map { it.device })
        // A measure dropped is no longer changed; the others are
        measures.update(keys[0]) { it.with(openMs = 1) }
        measures.update(keys[4]) { it.with(openMs = 7) }
        assertEquals(listOf(null, null, 7L), measures.all.value.map { it.openMs })
    }

    @Test
    fun membersReachEachOtherWithoutTheOwner() = irohSyncTest { scope ->
        membersReachEachOtherWithoutTheOwner(scope, RelayConfig.NONE)
    }

    @Test
    fun aDeviceBackOnlineIsConnectedAgain() = irohSyncTest { scope ->
        val (ada, bob) = listOf("ada", "bob").map { RoamingDevice(it, scope, RelayConfig.NONE) }
        listOf(ada, bob).forEach { it.goOnline() }
        val document = ada.store.createDocument("Lab")
        assertNotNull(bob.sync).join(assertNotNull(ada.engine.invite(document.id, "Lab")))
        bob.awaitSame(document.id, ada)

        // Bob goes offline (another port when back); both go on working on the document
        bob.goOffline()
        ada.change(document.id) { AddPage.of(Page(orderKey = it.document.orderKeyAt(1))) }
        bob.change(document.id) { AddPage.of(Page(orderKey = it.document.orderKeyAt(0))) }
        bob.goOnline()
        bob.awaitSame(document.id, ada)
        assertEquals(3, assertNotNull(ada.snapshot(document.id)).pages.size)
        listOf(ada, bob).forEach { it.goOffline() }
    }

    @Test
    fun aDeviceOfflineNoLongerSaysWhereItIs() = irohSyncTest { scope ->
        val ada = RoamingDevice("ada", scope, RelayConfig.NONE)
        ada.goOnline()
        assertNotNull(ada.engine.ownAddresses.value[IrohTransport.NAME])
        ada.goOffline()
        assertNull(ada.engine.ownAddresses.value[IrohTransport.NAME])
    }

    @Test
    @OptIn(ExperimentalSyncApi::class)
    fun devicesOnLanDiscoverEachOtherWithoutRelaysOrDocumentTagsAndConverge() = irohSyncTest { scope ->
        val bus = MutableStateFlow<Map<String, LanService>>(emptyMap())
        fun lanDiscovery(): LanDiscovery = object : LanDiscovery {
            private var ownName: String? = null
            override val services: Flow<List<LanService>> = bus.map { it.values.toList() }

            override suspend fun advertise(name: String, port: Int, attributes: Map<String, String>) {
                ownName = name
                val service = LanService(name, "127.0.0.1", port, attributes)
                bus.value = bus.value + (name to service)
            }

            override fun close() {
                ownName?.let { name -> bus.value = bus.value - name }
            }
        }

        val adaDiscovery = lanDiscovery()
        val bobDiscovery = lanDiscovery()
        val adaBase = RoamingDevice("ada", scope, RelayConfig.NONE)
        val bobBase = RoamingDevice("bob", scope, RelayConfig.NONE)
        val adaTransport = IrohTransport(scope, IrohSecret.generate(), RelayConfig.NONE)
        val bobTransport = IrohTransport(scope, IrohSecret.generate(), RelayConfig.NONE)
        val adaSync = IrohSync(adaBase.engine, adaTransport, scope, retryMs = 200, firstDelayMs = 0, discovery = adaDiscovery, deviceName = { "Ada" })
        val bobSync = IrohSync(bobBase.engine, bobTransport, scope, retryMs = 200, firstDelayMs = 0, discovery = bobDiscovery, deviceName = { "Bob" })

        try {
            adaSync.start()
            bobSync.start()

            // Verify TXT announcements carry only v/i/n and never document tags
            val advertised = bus.value.values
            assertEquals(2, advertised.size)
            for (service in advertised) {
                assertEquals(setOf("v", "i", "n"), service.attributes.keys)
            }

            // Invitation without addresses: peers can only find each other via LanDiscovery + MemoryLookup
            val document = adaBase.store.createDocument("LAN Note")
            val invitation = assertNotNull(adaBase.engine.invite(document.id, "LAN Note", addresses = emptyMap()))
            assertTrue(invitation.addresses.isEmpty())
            bobSync.join(invitation)

            adaBase.change(document.id) { AddPage.of(Page(orderKey = it.document.orderKeyAt(1))) }
            bobBase.awaitSame(document.id, adaBase)

            bobBase.change(document.id) { AddPage.of(Page(orderKey = it.document.orderKeyAt(0))) }
            adaBase.awaitSame(document.id, bobBase)
            assertEquals(3, assertNotNull(adaBase.snapshot(document.id)).pages.size)

            awaitThat("Ada's LAN devices reflect Bob connected") {
                adaSync.devices.value.any { it.name == "Bob" && it.shared && it.connected }
            }
        } finally {
            adaSync.stop()
            bobSync.stop()
            adaBase.engine.stop()
            bobBase.engine.stop()
            adaDiscovery.close()
            bobDiscovery.close()
        }
    }

    @Test
    @OptIn(ExperimentalSyncApi::class)
    fun lanPeerReconnectsAfterRelayIsEnabledAndDisabledAgain() = irohSyncTest { scope ->
        val bus = MutableStateFlow<Map<String, LanService>>(emptyMap())
        fun lanDiscovery(): LanDiscovery = object : LanDiscovery {
            private var ownName: String? = null
            override val services: Flow<List<LanService>> = bus.map { it.values.toList() }

            override suspend fun advertise(name: String, port: Int, attributes: Map<String, String>) {
                ownName = name
                val service = LanService(name, "127.0.0.1", port, attributes)
                bus.value = bus.value + (name to service)
            }

            override fun close() {
                ownName?.let { name -> bus.value = bus.value - name }
            }
        }

        val adaDiscovery = lanDiscovery()
        val bobDiscovery = lanDiscovery()
        val adaBase = RoamingDevice("ada", scope, RelayConfig.NONE)
        val bobBase = RoamingDevice("bob", scope, RelayConfig.NONE)
        val adaSecret = IrohSecret.generate()
        var adaSync = IrohSync(
            adaBase.engine,
            IrohTransport(scope, adaSecret, RelayConfig.NONE),
            scope,
            retryMs = 200,
            firstDelayMs = 0,
            discovery = adaDiscovery,
            deviceName = { "Ada" }
        )
        val bobSync = IrohSync(
            bobBase.engine,
            IrohTransport(scope, IrohSecret.generate(), RelayConfig.NONE),
            scope,
            retryMs = 200,
            firstDelayMs = 0,
            discovery = bobDiscovery,
            deviceName = { "Bob" }
        )

        try {
            adaSync.start()
            bobSync.start()

            val document = adaBase.store.createDocument("Relay Toggle LAN")
            val invitation = assertNotNull(adaBase.engine.invite(document.id, "Relay Toggle LAN", addresses = emptyMap()))
            bobSync.join(invitation)

            adaBase.change(document.id) { AddPage.of(Page(orderKey = it.document.orderKeyAt(1))) }
            bobBase.awaitSame(document.id, adaBase)

            // Phase 2: Ada configures a relay (restarts on a new UDP port) while Bob remains LAN-only without a relay
            adaSync.stop()
            adaSync = IrohSync(
                adaBase.engine,
                IrohTransport(scope, adaSecret, RelayConfig(listOf("http://127.0.0.1:1"))),
                scope,
                retryMs = 200,
                firstDelayMs = 0,
                discovery = adaDiscovery,
                deviceName = { "Ada" }
            )
            adaSync.start()

            adaBase.change(document.id) { AddPage.of(Page(orderKey = it.document.orderKeyAt(2))) }
            bobBase.awaitSame(document.id, adaBase)
            bobBase.change(document.id) { AddPage.of(Page(orderKey = it.document.orderKeyAt(0))) }
            adaBase.awaitSame(document.id, bobBase)

            // Phase 3: Ada disables internet sharing again (restarts on a third UDP port)
            adaSync.stop()
            adaSync = IrohSync(
                adaBase.engine,
                IrohTransport(scope, adaSecret, RelayConfig.NONE),
                scope,
                retryMs = 200,
                firstDelayMs = 0,
                discovery = adaDiscovery,
                deviceName = { "Ada" }
            )
            adaSync.start()

            adaBase.change(document.id) { AddPage.of(Page(orderKey = it.document.orderKeyAt(3))) }
            bobBase.awaitSame(document.id, adaBase)
            bobBase.change(document.id) { AddPage.of(Page(orderKey = it.document.orderKeyAt(4))) }
            adaBase.awaitSame(document.id, bobBase)
            assertEquals(6, assertNotNull(adaBase.snapshot(document.id)).pages.size)
        } finally {
            adaSync.stop()
            bobSync.stop()
            adaBase.engine.stop()
            bobBase.engine.stop()
            adaDiscovery.close()
            bobDiscovery.close()
        }
    }
}
