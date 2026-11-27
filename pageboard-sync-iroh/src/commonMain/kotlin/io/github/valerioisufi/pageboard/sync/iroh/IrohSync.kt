package io.github.valerioisufi.pageboard.sync.iroh

import io.github.valerioisufi.pageboard.sync.ConnectionMeasure
import io.github.valerioisufi.pageboard.sync.NetworkReport
import io.github.valerioisufi.pageboard.sync.SyncEngine
import io.github.valerioisufi.pageboard.sync.SyncNetwork
import io.github.valerioisufi.pageboard.sync.protocol.DocumentKey
import io.github.valerioisufi.pageboard.sync.protocol.Invitation
import io.github.valerioisufi.pageboard.sync.protocol.SyncException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import io.github.valerioisufi.pageboard.platform.currentTimeMillis
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlin.time.TimeSource
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import io.github.valerioisufi.pageboard.sync.protocol.ExperimentalSyncApi

/**
 * Keeps the shared documents of this device the same as on the other members over the internet
 * (GRASP Controller of working with the others wherever they are): it starts the iroh [transport],
 * says where this device is ([SyncEngine.publishAddress]), serves the channels the others open,
 * and connects to the members of the shared documents not connected yet, at the addresses they
 * gave ([SyncEngine.addresses]), and to the owner of the invitations joined, at the address of
 * the invitation.
 *
 * Between two members, the one with the smaller identity ([SyncEngine.device]) connects as soon
 * as it can, the other one when the connection is still missing at the next round. Every
 * [retryMs] it makes again the connections lost; [refresh] does it at once (after the background,
 * a change of network). A member connected through another transport (the local network) is not
 * connected to again: the first round waits [firstDelayMs], so that the local network goes first.
 *
 * It measures the connections it opens ([measures]): for the tests on real networks.
 */
@ExperimentalSyncApi
public class IrohSync(
    private val engine: SyncEngine,
    private val transport: IrohTransport,
    private val scope: CoroutineScope,
    private val retryMs: Long = 10_000,
    private val firstDelayMs: Long = 3_000,
    private val connectTimeoutMs: Long = 15_000
) : SyncNetwork {
    private val mutex = Mutex()

    /** The connections opened by this device (being made or made): to a device, about a document. */
    private val connections = mutableMapOf<Pair<String, String>, Job>()

    /** The address of the owner of each invitation joined, by document. */
    private val owners = mutableMapOf<String, String>()
    private var job: Job? = null
    private val measured = ConnectionMeasures()

    /**
     * What the last connections this device opened took (the last 64, the oldest first): the
     * other devices measure the connections they open. In memory only.
     */
    public val measures: StateFlow<List<ConnectionMeasure>> get() = measured.all

    /** Starts the transport, says where this device is, serves the others and connects to them. */
    override suspend fun start() {
        if (job != null) return
        transport.start()
        publish()
        @OptIn(FlowPreview::class)
        job = scope.launch {
            launch { transport.incoming.collect { engine.accept(it) } }
            launch {
                delay(firstDelayMs)
                connect(missingOnly = false)
                while (true) {
                    delay(retryMs)
                    // Its relay reached late, or another one: the others are told
                    publish()
                    connect(missingOnly = true)
                }
            }
            // A member arrived or moved, a document shared or joined: at once
            launch {
                merge(engine.addresses.drop(1), engine.memberships.drop(1), engine.spaceMemberships.drop(1), engine.sharingChanged)
                    .debounce(DEBOUNCE_MS)
                    .collect { connect(missingOnly = false) }
            }
        }
    }

    /**
     * Joins the document of [invitation]: through its owner, at its address on iroh (if the
     * invitation has one).
     */
    override suspend fun join(invitation: Invitation) {
        engine.join(invitation)
        invitation.addresses[IrohTransport.NAME]?.let { address -> mutex.withLock { owners[invitation.documentId] = address } }
        if (job != null) connect(missingOnly = true)
    }

    /**
     * Makes again what was lost: tells the transport that the network changed when
     * [networkChanged], says where this device is now, connects to the members missing.
     */
    override suspend fun refresh(networkChanged: Boolean) {
        if (job == null) return
        if (networkChanged) transport.networkChanged()
        publish()
        connect(missingOnly = true)
    }

    /** Stops: the connections, the transport, and this device no longer says where it is. */
    override suspend fun stop() {
        job?.cancel()
        job = null
        mutex.withLock {
            connections.values.forEach { it.cancel() }
            connections.clear()
        }
        engine.publishAddress(IrohTransport.NAME, null)
        transport.close()
    }

    /** The relays reached, the kinds of the direct addresses, and the measures of the connections. */
    override suspend fun report(): NetworkReport {
        val parts = transport.currentAddress()?.split(' ')?.drop(1).orEmpty()
        val relays = parts.filter { "://" in it }
        val kinds = parts.filter { "://" !in it }.map(::addressKind)
            .groupingBy { it }.eachCount().map { (kind, count) -> if (count > 1) "$kind ×$count" else kind }
        return NetworkReport(relays, kinds, measured.all.value)
    }

    /**
     * Says where this device is: its identifier and its relays, which do not change with the
     * network (the direct addresses are found through the relays); everything without relays.
     */
    private suspend fun publish() {
        val address = transport.currentAddress() ?: return
        val parts = address.split(' ')
        val relays = parts.drop(1).filter { "://" in it }
        engine.publishAddress(IrohTransport.NAME, if (relays.isEmpty()) address else (parts.take(1) + relays).joinToString(" "))
    }

    /**
     * Connects to the members of the shared documents not connected, and to the owners of the
     * invitations joined: when [missingOnly], wherever a connection is missing; otherwise also only
     * where this device is the one to connect first.
     */
    private suspend fun connect(missingOnly: Boolean) {
        val me = engine.device
        val connected = engine.peers.value.mapTo(HashSet()) { it.documentId to it.device }
        val connectedDocuments = engine.peers.value.mapTo(HashSet()) { it.documentId }
        val addresses = engine.addresses.value
        val owners = mutex.withLock { owners.toMap() }
        // Of the documents and of the shared folders (their connections are made as the documents'),
        // by access: the members of each one with its key (a document through a shared folder and
        // through its own sharing reaches the members of both)
        for (access in engine.connectionAccesses()) {
            val documentId = access.documentId
            // The current key first (an older one is for a device still on it)
            val key = access.keys.firstOrNull() ?: continue
            val membership = access.membership
            if (membership == null) {
                // Joining: through the owner only
                val owner = owners[documentId] ?: continue
                if (documentId !in connectedDocuments) open(owner.substringBefore(' '), owner, documentId, key, member = false)
                continue
            }
            if (membership.ended) continue
            for (member in membership.members) {
                val device = member.device
                if (device == me || (documentId to device) in connected) continue
                if (!missingOnly && device < me) continue
                val address = addresses[device]?.get(IrohTransport.NAME)?.address ?: continue
                open(device, address, documentId, key)
            }
        }
    }

    /**
     * Connects to [peer] at [address] about [documentId], unless connecting to it already: a
     * [member] by its identity, else the owner of an invitation by its iroh identifier.
     */
    private suspend fun open(peer: String, address: String, documentId: String, key: DocumentKey, member: Boolean = true) = mutex.withLock {
        val id = peer to documentId
        if (connections[id]?.isActive == true) return@withLock
        connections[id] = scope.launch {
            val start = TimeSource.Monotonic.markNow()
            val measure = measured.start(ConnectionMeasure(peer, documentId, askedAt = currentTimeMillis()))
            fun elapsed() = start.elapsedNow().inWholeMilliseconds
            var error: String? = null
            val channel = withTimeoutOrNull(connectTimeoutMs) {
                try {
                    transport.connect(address)
                } catch (e: SyncException) {
                    error = e.message ?: "failed"
                    null
                }
            }
            if (channel == null) {
                val reason = error ?: "no answer within $connectTimeoutMs ms"
                measured.update(measure) { it.with(closedMs = elapsed(), error = reason) }
                return@launch
            }
            measured.update(measure) { it.with(openMs = elapsed()) }
            val iroh = channel as? IrohChannel
            // As long as the connection lasts
            val link = engine.connect(channel, documentId, key)
            val authorization = launch {
                // The owner of an invitation is known by its identity once authorized
                val authorized = engine.peers.first { peers ->
                    peers.any { it.documentId == documentId && (it.device == peer || !member) }
                }.first { it.documentId == documentId && (it.device == peer || !member) }
                measured.update(measure) { it.with(device = authorized.device, authorizedMs = elapsed()) }
            }
            val sampler = launch(IrohDispatcher) {
                while (isActive) {
                    val stats = iroh?.stats()
                    measured.update(measure) {
                        it.with(directMs = it.directMs ?: elapsed().takeIf { stats?.isDirect == true }, stats = stats)
                    }
                    // Often while a direct path may be found, seldom after
                    delay(if (elapsed() < FAST_SAMPLING_MS) FAST_SAMPLE_MS else SLOW_SAMPLE_MS)
                }
            }
            try {
                link.join()
            } finally {
                authorization.cancel()
                sampler.cancel()
                // The connection may be closed with its last channel: the bytes last read stay
                val stats = iroh?.stats()
                measured.update(measure) { it.with(closedMs = elapsed(), stats = stats) }
            }
        }
    }

    internal companion object {
        const val DEBOUNCE_MS = 200L

        /**
         * The kind of a direct address (`ip:port`, `[ipv6]:port`): IPv4 or IPv6, private (a local
         * network, the shared addresses of a carrier, link-local) or public. Never the address.
         */
        fun addressKind(address: String): String {
            val host = if (address.startsWith('[')) address.substringAfter('[').substringBefore(']') else address.substringBeforeLast(':')
            if (':' in host) {
                // The loopback and the unspecified address begin with "::"
                if (host.startsWith("::")) return "IPv6 private"
                val first = host.substringBefore(':').toIntOrNull(16) ?: return "IPv6"
                val private = first and 0xffc0 == 0xfe80 || first and 0xfe00 == 0xfc00
                return if (private) "IPv6 private" else "IPv6 public"
            }
            val bytes = host.split('.').mapNotNull { it.toIntOrNull() }
            if (bytes.size != 4) return "other"
            val (a, b) = bytes
            val private = a == 10 || a == 127 || (a == 172 && b in 16..31) || (a == 192 && b == 168) ||
                (a == 100 && b in 64..127) || (a == 169 && b == 254)
            return if (private) "IPv4 private" else "IPv4 public"
        }

        /** The statistics of a connection read every [FAST_SAMPLE_MS] for its first [FAST_SAMPLING_MS], then every [SLOW_SAMPLE_MS]. */
        const val FAST_SAMPLE_MS = 250L
        const val FAST_SAMPLING_MS = 30_000L
        const val SLOW_SAMPLE_MS = 5_000L
    }
}
