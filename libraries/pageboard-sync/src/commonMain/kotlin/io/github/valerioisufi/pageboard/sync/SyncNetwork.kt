package io.github.valerioisufi.pageboard.sync

import io.github.valerioisufi.pageboard.sync.protocol.ExperimentalSyncApi
import io.github.valerioisufi.pageboard.sync.protocol.Invitation
import kotlinx.coroutines.CoroutineScope

/**
 * A way the devices find and reach each other (GRASP Polymorphism): the local network
 * (`LanSync`), the internet (`IrohSync`). Each one keeps the shared documents of its engine the
 * same as on the devices it reaches; an application runs the ones it wants at once.
 */
public interface SyncNetwork {
    /** Starts finding and reaching the other devices. */
    public suspend fun start()

    /** Joins the document of [invitation], through its owner where this network reaches it. */
    public suspend fun join(invitation: Invitation)

    /**
     * Makes again at once what was lost; [networkChanged]: after the background, or when the
     * device moved to another network.
     */
    public suspend fun refresh(networkChanged: Boolean = false)

    public suspend fun stop()

    /** What this network can say of itself for the report of a check; `null` (the default): nothing. */
    @ExperimentalSyncApi
    public suspend fun report(): NetworkReport? = null
}

/**
 * The synchronization over the internet an application gives (GRASP Protected Variations: the
 * modules showing it do not depend on the engine of the connections): `IrohInternet` of
 * `pageboard-sync-iroh`.
 */
public interface InternetSync {
    /** Whether it works on this device (its native library is there). */
    public val isAvailable: Boolean

    /**
     * The network of [engine] through the relay [relay] with the access [token] (empty: none);
     * an empty [relay]: the public relays of the authors of the engine, for trying it.
     */
    public fun network(engine: SyncEngine, scope: CoroutineScope, relay: String, token: String): SyncNetwork

    /**
     * The store of the changes kept for the devices offline [store] (its identifier, see
     * `docs/plans/store-and-forward-relay.md`) reached through the relay [relay] with [token];
     * `null` when this synchronization has no store, or [store] is empty.
     */
    public fun mailboxStore(scope: CoroutineScope, relay: String, token: String, store: String): MailboxStore? = null

    /**
     * Multi-tenant variant of [network] that pulls scoped relay bearer tokens from [tokenProvider].
     */
    @ExperimentalSyncApi
    public fun network(
        engine: SyncEngine,
        scope: CoroutineScope,
        relay: String,
        token: String,
        tokenProvider: SyncTokenProvider?
    ): SyncNetwork = network(engine, scope, relay, token)

    /**
     * Multi-tenant variant of [mailboxStore] that pulls scoped mailbox/relay bearer tokens from [tokenProvider].
     */
    @ExperimentalSyncApi
    public fun mailboxStore(
        scope: CoroutineScope,
        relay: String,
        token: String,
        store: String,
        tokenProvider: SyncTokenProvider?
    ): MailboxStore? = mailboxStore(scope, relay, token, store)
}

/**
 * What a network can say of itself for the report of a check, for whoever helps (see
 * `docs/plans/internet-sync.md`, phase 7): nothing of it travels or is stored.
 *
 * @param relays the relays this device reached (their addresses), empty for none.
 * @param addressKinds the kinds of the direct addresses this device publishes ("IPv4 private",
 *   "IPv6 public"...), never the addresses themselves: the report is shared.
 * @param connections what the last connections this device opened took, the oldest first.
 */
@ExperimentalSyncApi
public class NetworkReport(
    public val relays: List<String>,
    public val addressKinds: List<String>,
    public val connections: List<ConnectionMeasure>
)

/**
 * What one connection this device opened took: its times from when it was asked, and the bytes
 * it carried through the relays and directly.
 *
 * The times are in milliseconds after [askedAt], `null` while the step has not come (or never
 * will: a connection that failed has an [error]).
 */
@ExperimentalSyncApi
public class ConnectionMeasure(
    /** The device connected to (its identity), or the owner of an invitation by its address. */
    public val device: String,
    /** The document (or shared folder) the connection is about. */
    public val documentId: String,
    /** When the connection was asked, in milliseconds since the epoch. */
    public val askedAt: Long,
    /** When the channel was open. */
    public val openMs: Long? = null,
    /** When the other device was authorized on it (its identity proven, the membership checked). */
    public val authorizedMs: Long? = null,
    /** When a direct path was first taken, `null` while it goes through a relay only. */
    public val directMs: Long? = null,
    /** When it ended. */
    public val closedMs: Long? = null,
    /** Why it could not be made. */
    public val error: String? = null,
    public val relaySent: Long = 0,
    public val relayReceived: Long = 0,
    public val directSent: Long = 0,
    public val directReceived: Long = 0,
    /** The round-trip time of the path it takes now (or took last), in milliseconds. */
    public val rttMs: Long = 0,
    /** Whether it goes directly now (or went last), rather than through a relay. */
    public val isDirect: Boolean = false
)
