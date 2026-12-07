package io.github.valerioisufi.pageboard.sync.iroh

import io.github.valerioisufi.pageboard.model.Page
import io.github.valerioisufi.pageboard.model.change.AddPage
import io.github.valerioisufi.pageboard.store.InMemoryKeyValueStorage
import io.github.valerioisufi.pageboard.store.KeyValueDocumentStore
import io.github.valerioisufi.pageboard.store.OpenDocuments
import io.github.valerioisufi.pageboard.sync.MailboxAuth
import io.github.valerioisufi.pageboard.sync.PutResult
import io.github.valerioisufi.pageboard.sync.StoreSharedDocuments
import io.github.valerioisufi.pageboard.sync.SyncEngine
import io.github.valerioisufi.pageboard.sync.protocol.DeviceIdentity
import io.github.valerioisufi.pageboard.sync.protocol.MailboxKey
import io.github.valerioisufi.pageboard.sync.protocol.Replica
import io.github.valerioisufi.pageboard.sync.protocol.Role
import io.github.valerioisufi.pageboard.sync.protocol.Route
import io.github.valerioisufi.pageboard.sync.protocol.SyncException
import io.github.valerioisufi.pageboard.sync.protocol.exportMailboxSecret
import io.github.valerioisufi.pageboard.sync.protocol.mlsGroupId
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** Two endpoints meeting through a relay, as devices on different networks do. */
class IrohRelayTest {

    /**
     * The relay of the tests (`dev_relay`, plain HTTP on the loopback) while [body] runs; with
     * [token], it admits only the devices giving it.
     */
    private fun withRelay(token: String? = null, body: (url: String) -> Unit) {
        val binary = assertNotNull(System.getProperty("pageboard.iroh.devRelay"), "the relay of the tests")
        val command = listOf(binary) + if (token != null) listOf("0", token) else emptyList()
        val process = ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.INHERIT).start()
        try {
            val url = assertNotNull(process.inputStream.bufferedReader().readLine(), "the address of the relay")
            body(url)
        } finally {
            process.outputStream.close()
            process.destroy()
        }
    }

    @Test
    fun twoEndpointsMeetThroughTheirRelayByIdentifierOnly() = withRelay { relay ->
        irohSyncTest { scope ->
            val first = IrohTransport(scope, IrohSecret.generate(), RelayConfig(listOf(relay)))
            val second = IrohTransport(scope, IrohSecret.generate(), RelayConfig(listOf(relay)))
            try {
                first.start()
                val address = second.start(timeoutMs = 10_000)
                assertTrue(relay in address, address)
                // What a device learns of another one: its identifier and its relay, no direct address
                val learned = address.split(' ').filter { ':' !in it || "://" in it }.joinToString(" ")
                val outgoing = first.connect(learned)
                val frame = ByteArray(300_000) { 7 }
                outgoing.send(frame)
                val incoming = second.incoming.first()
                assertContentEquals(frame, incoming.receive())
                assertNotEquals(Route.UNKNOWN, outgoing.route)
                outgoing.close()
                incoming.close()
            } finally {
                first.close()
                second.close()
            }
        }
    }

    @Test
    fun devicesMeetingThroughTheRelayKeepTheDocumentsTheSame() = withRelay { relay ->
        irohSyncTest { scope ->
            // What a device learns of another one: its identifier and its relay
            threeDevicesKeepTheDocumentTheSame(scope, RelayConfig(listOf(relay))) { device ->
                device.address.split(' ').filter { ':' !in it || "://" in it }.joinToString(" ")
            }
        }
    }

    @Test
    fun theConnectionsThroughTheRelayAreMeasured() = withRelay { relay ->
        irohSyncTest { scope -> connectionsAreMeasured(scope, RelayConfig(listOf(relay)), throughRelay = true) }
    }

    @Test
    fun membersReachEachOtherThroughTheRelayWithoutTheOwner() = withRelay { relay ->
        irohSyncTest { scope -> membersReachEachOtherWithoutTheOwner(scope, RelayConfig(listOf(relay))) }
    }

    @Test
    fun aRelayWithATokenAdmitsTheDevicesGivingIt() = withRelay(token = "secret of the relay") { relay ->
        irohSyncTest { scope ->
            fun transport(token: String?) = IrohTransport(scope, IrohSecret.generate(), RelayConfig(listOf(relay), token), connectTimeoutMs = 3_000)

            /** The address of [transport] as the others learn it: its identifier and its relay. */
            suspend fun learned(transport: IrohTransport) =
                transport.start().split(' ').filter { ':' !in it || "://" in it }.joinToString(" ")

            val admitted = transport("secret of the relay")
            val address = learned(admitted)
            val client = transport("secret of the relay").apply { start() }
            client.connect(address).send("through the relay".encodeToByteArray())
            assertEquals("through the relay", admitted.incoming.first().receive()?.decodeToString())

            // Without the token the relay refuses it: the device is not reached there
            val stranger = transport("another")
            stranger.start(timeoutMs = 3_000)
            assertFailsWith<SyncException> { stranger.connect(address) }
            listOf(admitted, client, stranger).forEach { it.close() }
        }
    }

    /** The store (`mailbox_store --dev`) beside [relay] with [token] while [body] runs, given its address. */
    private fun withStore(relay: String, token: String, body: (address: String) -> Unit) {
        val binary = assertNotNull(System.getProperty("pageboard.iroh.mailboxStore"), "the store of the tests")
        val process = ProcessBuilder(binary, "--dev", relay, token).redirectError(ProcessBuilder.Redirect.INHERIT).start()
        try {
            body(assertNotNull(process.inputStream.bufferedReader().readLine(), "the address of the store"))
        } finally {
            process.outputStream.close()
            process.destroy()
        }
    }

    @Test
    fun devicesNeverOnlineTogetherMeetThroughTheStoreBesideTheRelay() = withRelay(token = "secret of the relay") { relay ->
        withStore(relay, "secret of the relay") { address ->
            irohSyncTest { scope ->
                // What the applications are given: the identifier of the store; its relay is theirs
                val store = address.substringBefore(' ')
                devicesNeverOnlineTogetherMeetThroughTheStore(scope, RelayConfig(listOf(relay), "secret of the relay"), store)
            }
        }
    }

    @Test
    fun offlineRemovalEpochRotationAndPolicyWorkOverRealMailboxStoreWithOpenMls() = withRelay(token = "secret of the relay") { relay ->
        withStore(relay, "secret of the relay") { address ->
            irohSyncTest { scope ->
                val storeId = address.substringBefore(' ')
                val relays = RelayConfig(listOf(relay), "secret of the relay")
                val mailboxRelays = relays.copy(store = storeId)

                class MlsPeer(val name: String) {
                    val identity = DeviceIdentity.generate()
                    val mls = assertNotNull(NativeMlsGroupService.openOrNull(identity, dbPath = null))
                    val store = KeyValueDocumentStore(
                        InMemoryKeyValueStorage().apply {
                            set("pageboard.index", """{"replicaId":"${Replica.of(identity.publicKey)}","identitySlot":"${DeviceIdentity.DEFAULT_SLOT}"}""")
                        },
                        scope = scope
                    )
                    val documents = OpenDocuments(store, Dispatchers.Default.limitedParallelism(1), scope)
                    val shared = StoreSharedDocuments(store, documents)
                    val engine = SyncEngine(documents, shared, scope, { name }, identity = identity, mls = mls)
                    val transport = IrohTransport(scope, IrohSecret.generate(), relays)
                    lateinit var addr: String

                    suspend fun goOnline() {
                        addr = transport.start(timeoutMs = 10_000)
                        scope.launch { transport.incoming.collect { engine.accept(it) } }
                    }

                    fun goOffline() = transport.close()

                    suspend fun connectTo(peerAddr: String, docId: String) {
                        val key = engine.connectionKeys().first { it.first == docId }.second
                        engine.connect(transport.connect(peerAddr), docId, key)
                    }

                    suspend fun pageCount(docId: String): Int? {
                        val open = documents.open(docId) ?: return null
                        return open.edit { it.document.pages.size }.also { documents.close(open) }
                    }
                }

                val ada = MlsPeer("Ada")
                val bob = MlsPeer("Bob")
                val carl = MlsPeer("Carl")
                val dan = MlsPeer("Dan")
                try {
                    listOf(ada, bob, carl, dan).forEach { it.goOnline() }
                    val doc = ada.store.createDocument("Lab")

                    suspend fun admit(peer: MlsPeer, role: Role) {
                        val inv = assertNotNull(ada.engine.invite(doc.id, "Lab", role))
                        peer.engine.join(inv)
                        val learnedAda = ada.addr.split(' ').filter { ':' !in it || "://" in it }.joinToString(" ")
                        peer.connectTo(learnedAda, doc.id)
                        awaitThat("${peer.name} joined") {
                            peer.shared.stateOf(doc.id) != null && peer.pageCount(doc.id) == 1
                        }
                    }

                    admit(bob, Role.EDITOR)
                    admit(carl, Role.EDITOR)
                    admit(dan, Role.READER)
                    awaitThat("Ada has all 4 members") {
                        ada.engine.memberships.value[doc.id]?.members?.size == 4
                    }

                    // All go offline before removal
                    listOf(ada, bob, carl, dan).forEach {
                        it.goOffline()
                        it.engine.stop()
                    }
                    val epochBefore = assertNotNull(ada.shared.stateOf(doc.id)).epoch
                    ada.engine.removeMember(doc.id, carl.identity.publicKey)
                    val epochAfter = epochBefore + 1
                    assertEquals(epochAfter, assertNotNull(ada.shared.stateOf(doc.id)).epoch)

                    val mailboxes = IrohMailboxStore(scope, mailboxRelays)
                    // Ada adds a page in the new epoch and uploads policy + MlsCommit + epoch edit to real mailbox_store
                    val openAda = assertNotNull(ada.documents.open(doc.id))
                    openAda.edit { it.submit(AddPage.of(Page(orderKey = it.document.orderKeyAt(1)))) }
                    ada.documents.close(openAda)
                    assertTrue(ada.engine.visit(mailboxes).left > 0)

                    // Bob visits offline -> fetches MlsCommitEntry from epoch N -> advances real OpenMLS to N+1 -> fetches epoch N+1 edit!
                    bob.engine.visit(mailboxes)
                    assertEquals(epochAfter, assertNotNull(bob.shared.stateOf(doc.id)).epoch)
                    assertEquals(2, bob.pageCount(doc.id), "Bob received Ada's edit after offline MLS rotation")
                    assertFalse(assertNotNull(bob.engine.mailboxOf(doc.id)).newKeyMissing)

                    // Bob writes in new epoch -> Ada gets it through real mailbox_store
                    val openBob = assertNotNull(bob.documents.open(doc.id))
                    openBob.edit { it.submit(AddPage.of(Page(orderKey = it.document.orderKeyAt(2)))) }
                    bob.documents.close(openBob)
                    assertTrue(bob.engine.visit(mailboxes).left > 0)
                    ada.engine.visit(mailboxes)
                    assertEquals(3, ada.pageCount(doc.id))

                    // Carl visits -> sees removal & cannot decrypt new epoch
                    carl.engine.visit(mailboxes)
                    assertNull(carl.engine.memberships.value[doc.id]?.memberOf(carl.identity.publicKey))
                    assertEquals(1, carl.pageCount(doc.id))

                    // Dan (READER) visits -> receives all 3 pages and publishes versions slot, yet is refused on direct log/slot writes
                    dan.engine.visit(mailboxes)
                    assertEquals(3, dan.pageCount(doc.id))
                    val danKey = MailboxKey.fromSecret(dan.mls.exportMailboxSecret(mlsGroupId(doc.id)), ada.identity.publicKey)
                    val session = mailboxes.open()
                    val bogusLog = listOf(ByteArray(1052) { 1 })
                    assertTrue(session.put(danKey.capability, null, bogusLog, MailboxAuth.signPut(dan.identity, danKey.capability, null, bogusLog)) is PutResult.Refused)
                    val memSlot = danKey.slot("membership")
                    assertTrue(session.put(danKey.capability, memSlot, bogusLog, MailboxAuth.signPut(dan.identity, danKey.capability, memSlot, bogusLog)) is PutResult.Refused)
                    session.close()
                } finally {
                    listOf(ada, bob, carl, dan).forEach {
                        it.engine.stop()
                        it.goOffline()
                        it.mls.close()
                    }
                }
            }
        }
    }
}
