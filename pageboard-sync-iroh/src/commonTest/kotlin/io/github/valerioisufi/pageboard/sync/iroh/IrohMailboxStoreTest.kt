package io.github.valerioisufi.pageboard.sync.iroh

import io.github.valerioisufi.pageboard.model.Page
import io.github.valerioisufi.pageboard.model.change.AddPage
import io.github.valerioisufi.pageboard.sync.ChannelMailboxStore
import io.github.valerioisufi.pageboard.sync.InMemoryMailboxStore
import io.github.valerioisufi.pageboard.sync.MailboxStore
import io.github.valerioisufi.pageboard.sync.protocol.SyncException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * Two devices never online together meet through a store reached over iroh at [store] (an address,
 * see [RelayConfig.store]), through [relays]: Ada and Bob share a document, then each one changes it
 * while the other is offline, through the store only.
 */
internal suspend fun devicesNeverOnlineTogetherMeetThroughTheStore(scope: CoroutineScope, relays: RelayConfig, store: String) {
    val (ada, bob) = listOf("ada", "bob").map { IrohDevice(it, scope, relays) }
    ada.goOnline()
    bob.goOnline()
    val document = ada.store.createDocument("Lab")
    val invitation = assertNotNull(ada.engine.invite(document.id, "Lab"))
    bob.engine.join(invitation)
    bob.connectTo(ada.address, document.id)
    bob.awaitSame(document.id, ada)
    ada.goOffline()
    bob.goOffline()
    ada.engine.stop()
    bob.engine.stop()
    val mailboxes: MailboxStore = IrohMailboxStore(scope, relays.copy(store = store))

    ada.change(document.id) { AddPage.of(Page(orderKey = it.document.orderKeyAt(1))) }
    assertTrue(ada.engine.visit(mailboxes).left > 0)
    bob.engine.visit(mailboxes)
    assertEquals(2, assertNotNull(bob.snapshot(document.id)).pages.size, "through the store, Ada offline")
    bob.change(document.id) { AddPage.of(Page(orderKey = it.document.orderKeyAt(0))) }
    bob.engine.visit(mailboxes)
    ada.engine.visit(mailboxes)
    assertEquals(bob.snapshot(document.id), ada.snapshot(document.id))
}

class IrohMailboxStoreTest {
    /** A store in memory served on an endpoint of its own ([IrohMailboxStore.ALPN]) while [body] runs. */
    private suspend fun withStore(scope: CoroutineScope, token: String, body: suspend (address: String) -> Unit) {
        val transport = IrohTransport(scope, IrohSecret.generate(), RelayConfig.NONE, 15_000, IrohMailboxStore.ALPN)
        val address = transport.start()
        val memory = InMemoryMailboxStore()
        scope.launch { transport.incoming.collect { channel -> launch { ChannelMailboxStore.serve(memory, channel, token) } } }
        try {
            body(address)
        } finally {
            transport.close()
        }
    }

    @Test
    fun devicesNeverOnlineTogetherMeetThroughAStoreOverIroh() = irohSyncTest { scope ->
        withStore(scope, "") { address -> devicesNeverOnlineTogetherMeetThroughTheStore(scope, RelayConfig.NONE, address) }
    }

    @Test
    fun aStoreAsksForItsTokenAndItsEndpointOnly() = irohSyncTest { scope ->
        withStore(scope, "secret") { address ->
            assertFailsWith<SyncException> { IrohMailboxStore(scope, RelayConfig(token = "guess", store = address)).open() }
            IrohMailboxStore(scope, RelayConfig(token = "secret", store = address)).open().close()
            // Without a store; another endpoint than the store's (the synchronization of a device)
            assertFailsWith<SyncException> { IrohMailboxStore(scope, RelayConfig.NONE).open() }
            val device = IrohTransport(scope, IrohSecret.generate(), RelayConfig.NONE)
            val other = device.start()
            assertFailsWith<SyncException> { IrohMailboxStore(scope, RelayConfig(token = "secret", store = other), connectTimeoutMs = 3_000).open() }
            device.close()
        }
    }
}
