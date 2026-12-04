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
import io.github.valerioisufi.pageboard.sync.protocol.DeviceIdentity
import io.github.valerioisufi.pageboard.sync.protocol.Replica
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** A device synchronizing its documents over iroh, through [relays]. */
internal class IrohDevice(val name: String, private val scope: CoroutineScope, relays: RelayConfig) {
    val identity = DeviceIdentity.generate()
    val store = KeyValueDocumentStore(
        InMemoryKeyValueStorage().apply {
            set("pageboard.index", """{"replicaId":"${Replica.of(identity.publicKey)}","identitySlot":"${DeviceIdentity.DEFAULT_SLOT}"}""")
        },
        scope = scope
    )
    val documents = OpenDocuments(store, Dispatchers.Default.limitedParallelism(1), scope)
    val engine = SyncEngine(documents, InMemorySharedDocuments(), scope, { name }, NoFiles, identity = identity)
    val transport = IrohTransport(scope, IrohSecret.generate(), relays)
    lateinit var address: String

    private object NoFiles : ResourceFiles {
        override fun read(path: String): ByteArray? = null
        override fun write(bytes: ByteArray, extension: String): String? = null
    }

    /** Starts its endpoint and serves the channels the others open. */
    suspend fun goOnline() {
        address = transport.start()
        scope.launch { transport.incoming.collect { engine.accept(it) } }
    }

    fun goOffline() = transport.close()

    /** Connects to the device at [address] about [documentId] (as a member, or joining it). */
    suspend fun connectTo(address: String, documentId: String) {
        val key = engine.connectionKeys().first { it.first == documentId }.second
        links += engine.connect(transport.connect(address), documentId, key)
    }

    /** The connections this device opened ([connectTo]), each one as long as it lasts. */
    private val links = mutableListOf<Job>()

    suspend fun change(documentId: String, block: (DocumentSession) -> DocumentChange?) {
        val open = assertNotNull(documents.open(documentId))
        open.edit { session -> block(session)?.let { session.submit(it) } }
        documents.close(open)
    }

    suspend fun snapshot(documentId: String): DocumentSnapshot? {
        val open = documents.open(documentId) ?: return null
        return open.edit { it.document.snapshot() }.also { documents.close(open) }
    }

    suspend fun awaitSame(documentId: String, other: IrohDevice, vararg others: IrohDevice) {
        awaitThat("$name to have the document as ${other.name} has it", { (listOf(this, other) + others).joinToString("; ") { it.describe() } }) {
            val mine = snapshot(documentId)
            mine != null && mine == other.snapshot(documentId)
        }
    }

    /** What this device works with now, for the message of a wait that timed out. */
    fun describe(): String = "${describe(name, engine)}, opened ${links.map { if (it.isActive) "open" else "ended" }}"
}

/** Runs [block] in real time, with a scope for the work of the devices (see [realTimeTest]). */
internal fun irohSyncTest(block: suspend (CoroutineScope) -> Unit) = realTimeTest(block)

/**
 * Three devices keeping a document the same over iroh: Ada shares it, Bob and Cy join through her
 * at the address [reach] gives of her; what each one changes reaches the others (relayed by Ada).
 */
internal suspend fun threeDevicesKeepTheDocumentTheSame(
    scope: CoroutineScope,
    relays: RelayConfig,
    reach: (IrohDevice) -> String = { it.address }
) {
    val (ada, bob, cy) = listOf("ada", "bob", "cy").map { IrohDevice(it, scope, relays) }
    listOf(ada, bob, cy).forEach { it.goOnline() }
    val document = ada.store.createDocument("Lab")
    val invitation = assertNotNull(ada.engine.invite(document.id, "Lab"))
    for (device in listOf(bob, cy)) {
        device.engine.join(invitation)
        device.connectTo(reach(ada), document.id)
    }
    ada.change(document.id) { AddPage.of(Page(orderKey = it.document.orderKeyAt(1))) }
    bob.awaitSame(document.id, ada, cy)
    cy.awaitSame(document.id, ada, bob)
    bob.change(document.id) { AddPage.of(Page(orderKey = it.document.orderKeyAt(0))) }
    // Ada in the message too: whether she still works with both
    cy.awaitSame(document.id, bob, ada)
    assertEquals(3, assertNotNull(ada.snapshot(document.id)).pages.size)
    listOf(ada, bob, cy).forEach { it.goOffline() }
}

class IrohSyncTest {
    @Test
    fun devicesConnectedDirectlyKeepTheDocumentsTheSame() = irohSyncTest { scope ->
        threeDevicesKeepTheDocumentTheSame(scope, RelayConfig.NONE)
    }
}
