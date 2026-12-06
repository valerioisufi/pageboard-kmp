package io.github.valerioisufi.pageboard.sync.iroh

import io.github.valerioisufi.pageboard.sync.InternetSync
import io.github.valerioisufi.pageboard.sync.MailboxStore
import io.github.valerioisufi.pageboard.sync.SyncEngine
import io.github.valerioisufi.pageboard.sync.SyncNetwork
import io.github.valerioisufi.pageboard.sync.lan.LanDiscovery
import io.github.valerioisufi.pageboard.sync.protocol.ExperimentalSyncApi
import kotlinx.coroutines.CoroutineScope

/**
 * Unified local-network and internet synchronization provider backed by iroh (`IrohSync`).
 */
@ExperimentalSyncApi
public object IrohInternet : InternetSync {
    override val isAvailable: Boolean get() = IrohTransport.isAvailable

    /**
     * Builds an internet-enabled [SyncNetwork] over [relay] with [token], enforcing
     * [IrohTransport.PRE_AUTH_MAX_FRAME] prior to `WireHello` negotiation.
     */
    override fun network(engine: SyncEngine, scope: CoroutineScope, relay: String, token: String): SyncNetwork =
        unifiedNetwork(
            engine = engine,
            scope = scope,
            discovery = null,
            deviceName = { "" },
            relaysEnabled = true,
            relay = relay,
            token = token,
            firstDelayMs = 3_000L
        )

    /**
     * Builds a single unified [IrohSync] instance covering both LAN ([discovery]) and internet
     * relays (when [relaysEnabled] is true, else `RelayConfig.NONE`).
     */
    public fun unifiedNetwork(
        engine: SyncEngine,
        scope: CoroutineScope,
        discovery: LanDiscovery? = null,
        deviceName: () -> String = { "" },
        relaysEnabled: Boolean = false,
        relay: String = "",
        token: String = "",
        firstDelayMs: Long = 0L
    ): IrohSync {
        val config = if (relaysEnabled) relays(relay, token) else RelayConfig.NONE
        val transport = IrohTransport(
            scope = scope,
            secret = IrohSecret.ofThisDevice(),
            relays = config,
            connectTimeoutMs = 15_000L,
            alpn = IrohTransport.ALPN,
            initialMaxFrame = IrohTransport.PRE_AUTH_MAX_FRAME
        )
        return IrohSync(
            engine = engine,
            transport = transport,
            scope = scope,
            firstDelayMs = firstDelayMs,
            discovery = discovery,
            deviceName = deviceName
        )
    }

    /** The store [store] beside the relay [relay]; `null` without one, or with the public relays of n0. */
    override fun mailboxStore(scope: CoroutineScope, relay: String, token: String, store: String): MailboxStore? {
        val relays = relays(relay, token)
        if (store.isBlank() || relays == RelayConfig.N0_PUBLIC) return null
        return IrohMailboxStore(scope, relays.copy(store = store.trim()))
    }

    private fun relays(relay: String, token: String): RelayConfig {
        val urls = relay.split(' ', '\n', ',').map { it.trim() }.filter { it.isNotEmpty() }.map { if ("://" in it) it else "https://$it" }
        return if (urls.isEmpty()) RelayConfig.N0_PUBLIC else RelayConfig(urls, token.trim().ifEmpty { null })
    }
}
