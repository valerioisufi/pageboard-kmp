package io.github.valerioisufi.pageboard.sync.iroh

import io.github.valerioisufi.pageboard.sync.BlobStore
import io.github.valerioisufi.pageboard.sync.SyncTokenProvider
import io.github.valerioisufi.pageboard.sync.protocol.ExperimentalSyncApi
import io.github.valerioisufi.pageboard.sync.protocol.MAX_FRAME_SIZE
import io.github.valerioisufi.pageboard.sync.protocol.SYNC_ALPN
import io.github.valerioisufi.pageboard.sync.protocol.SyncChannel
import io.github.valerioisufi.pageboard.sync.protocol.SyncException
import io.github.valerioisufi.pageboard.sync.protocol.SyncTransport
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Reaches the other devices over both the local network and internet with iroh: direct QUIC
 * when possible (including addresses injected from local discovery via [addLocalPeer]), or via
 * [relays] otherwise. All connections are authenticated and TLS 1.3 encrypted by iroh; every
 * stream enforces framed reads up to [initialMaxFrame] until updated by the protocol handshake.
 *
 * One connection per device, one stream per channel: channels to the same device share its
 * connection, closed with the last of them.
 */
public class IrohTransport internal constructor(
    private val scope: CoroutineScope,
    private val secret: IrohSecret,
    private val relays: RelayConfig,
    private val connectTimeoutMs: Long,
    /** Protocol ALPN the endpoint answers and connects with. */
    private val alpn: String,
    /** Initial maximum frame size enforced per stream until raised after handshake. */
    private val initialMaxFrame: Int = MAX_FRAME_SIZE,
    /** Optional directory storing persistent content-addressed BLAKE3 blobs (`null`: in-memory). */
    private val blobDir: String? = null,
    /** Optional account-agnostic token provider for multi-tenant relay authentication. */
    private val tokenProvider: SyncTokenProvider? = null
) : SyncTransport {
    public constructor(scope: CoroutineScope, secret: IrohSecret, relays: RelayConfig, connectTimeoutMs: Long = 15_000) :
        this(scope, secret, relays, connectTimeoutMs, ALPN, MAX_FRAME_SIZE, null, null)

    @ExperimentalSyncApi
    public constructor(
        scope: CoroutineScope,
        secret: IrohSecret,
        relays: RelayConfig,
        connectTimeoutMs: Long,
        tokenProvider: SyncTokenProvider?
    ) : this(scope, secret, relays, connectTimeoutMs, ALPN, MAX_FRAME_SIZE, null, tokenProvider)

    private val accepted = Channel<SyncChannel>(Channel.UNLIMITED)
    private val lock = SynchronizedObject()
    private val connections = mutableMapOf<String, Opened>()
    private val connectionPeers = mutableMapOf<Long, String>()
    private val localPeerAddresses = mutableMapOf<String, String>()
    private val streams = mutableMapOf<Long, IrohChannel>()
    private val pendingFrames = mutableMapOf<Long, MutableList<ByteArray>>()
    private val pendingClosed = mutableSetOf<Long>()
    private var node = 0L
    private var boundPort: Int? = null
    private var eventPump: Job? = null

    private fun node(): Long = synchronized(lock) { node }

    /** An outgoing connection being dialed or established, with active channel refcount. */
    private class Opened(val result: Deferred<CommandReplyCbor>) {
        var channels = 0
        val number: Long?
            get() = if (result.isCompleted && !result.isCancelled) {
                @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
                result.getCompleted().id
            } else {
                null
            }
    }

    override val incoming: Flow<SyncChannel> = accepted.receiveAsFlow()

    /** Content-addressed BLAKE3 blob store served over `pageboard/blobs/1` while this transport is started. */
    @ExperimentalSyncApi
    public val blobs: BlobStore = IrohBlobStore { node() }

    /** The identifier of this device to the others (its public key), once [start]ed. */
    public var id: String? = null
        private set

    /** The address the others reach this device at, as it was when [start] gave it. */
    public var address: String? = null
        private set

    internal val isStarted: Boolean get() = node() > 0L

    internal val hasRelays: Boolean get() = relays.bridgeRelays.isNotEmpty()

    /**
     * Starts the unified native sync node, begins pumping events and returns its [address],
     * waiting up to [timeoutMs] for home relay reachability when relays are configured.
     *
     * @throws SyncException without the native bridge, or when the endpoint cannot start.
     */
    public suspend fun start(timeoutMs: Long = 10_000): String {
        val bridge = bridge()
        address?.takeIf { node() > 0L }?.let { return it }
        val resolvedToken = tokenProvider?.token(SyncTokenProvider.AUDIENCE_RELAY)?.trim()?.ifEmpty { null }
            ?: relays.token.orEmpty()
        val config = NodeConfigCbor(
            secretKey = secret.bytes,
            relays = relays.bridgeRelays,
            token = resolvedToken,
            alpn = alpn,
            mlsDbPath = null,
            credentialIdentity = NODE_CREDENTIAL_IDENTITY,
            initialMaxFrame = initialMaxFrame.toLong(),
            blobDir = blobDir
        )
        val created = withContext(IrohDispatcher) { bridge.createNode(config) }
        val nodeId = created.node
        if (!created.ok || nodeId == null || nodeId <= 0L) {
            throw SyncException("iroh: ${created.error ?: "failed to start node"}")
        }
        synchronized(lock) { node = nodeId }
        id = created.endpointId
        eventPump = scope.launch(IrohDispatcher) { pumpEvents(bridge, nodeId) }
        val reply = try {
            withContext(IrohDispatcher) {
                bridge.command(nodeId, CommandCbor(t = "get_address", timeoutMs = timeoutMs))
            }.takeIf { it.ok } ?: throw SyncException("iroh: the endpoint is closed")
        } catch (e: Throwable) {
            close()
            throw e
        }
        val addr = reply.text ?: throw SyncException("iroh: the endpoint is closed")
        synchronized(lock) { boundPort = reply.id?.toInt()?.takeIf { it in 1..65_535 } }
        this.address = addr
        return addr
    }

    /** The address of this device now (its relays and direct addresses change with the network). */
    public suspend fun currentAddress(timeoutMs: Long = 0): String? {
        val nodeId = node().takeIf { it > 0L } ?: return null
        val reply = withContext(IrohDispatcher) {
            bridge().command(nodeId, CommandCbor(t = "get_address", timeoutMs = timeoutMs))
        }
        return reply.takeIf { it.ok }?.let { ok ->
            synchronized(lock) {
                ok.id?.toInt()?.takeIf { it in 1..65_535 }?.let { boundPort = it }
            }
            ok.text?.also { address = it }
        }
    }

    /** The first direct UDP port currently bound on this endpoint, or `null` when unavailable. */
    internal fun localPort(): Int? =
        synchronized(lock) { boundPort }?.takeIf { it in 1..65_535 }
            ?: address?.split(' ')?.drop(1)?.firstOrNull { "://" !in it }
                ?.substringAfterLast(':')?.toIntOrNull()?.takeIf { it in 1..65_535 }

    /** Tells the endpoint that the network changed (after background, Wi-Fi switch, etc.). */
    public suspend fun networkChanged() {
        val nodeId = node().takeIf { it > 0L } ?: return
        withContext(IrohDispatcher) { bridge().command(nodeId, CommandCbor(t = "network_change")) }
    }

    /** Registers or updates a locally discovered peer address into iroh's `MemoryLookup`. */
    internal suspend fun addLocalPeer(address: String) {
        val peerId = address.substringBefore(' ').trim()
        if (peerId.isEmpty()) return
        val nodeId = node().takeIf { it > 0L } ?: return
        val reply = withContext(IrohDispatcher) {
            bridge().command(nodeId, CommandCbor(t = "add_local_peer", address = address))
        }
        if (reply.ok) {
            val stale = synchronized(lock) {
                val previous = localPeerAddresses.put(peerId, address)
                if (previous != null && previous != address) connections.remove(peerId) else null
            }
            if (stale != null) withContext(IrohDispatcher) { closeConnection(stale) }
        }
    }

    /** Removes a previously discovered local peer from iroh's `MemoryLookup`. */
    internal suspend fun removeLocalPeer(peerId: String) {
        synchronized(lock) { localPeerAddresses.remove(peerId) }
        val nodeId = node().takeIf { it > 0L } ?: return
        withContext(IrohDispatcher) {
            bridge().command(nodeId, CommandCbor(t = "remove_local_peer", peerId = peerId))
        }
    }

    /**
     * Opens a channel to the device at [address]: a stream on its shared connection, dialed
     * first if none is open yet.
     */
    override suspend fun connect(address: String): SyncChannel {
        val bridge = bridge()
        val peerId = address.substringBefore(' ')
        repeat(2) {
            val opened = synchronized(lock) {
                val nodeId = node.takeIf { it > 0L } ?: throw SyncException("The transport is not started")
                connections.getOrPut(peerId) {
                    Opened(
                        scope.async(IrohDispatcher) {
                            bridge.command(
                                nodeId,
                                CommandCbor(t = "dial", address = address, alpn = alpn, timeoutMs = connectTimeoutMs)
                            )
                        }
                    )
                }.also { it.channels++ }
            }
            var transferred = false
            try {
                val dial = opened.result.await()
                val connId = dial.id
                if (!dial.ok || connId == null || connId <= 0L) {
                    forget(peerId, opened)
                    val message = dial.error ?: "failed"
                    throw SyncException(if ("timeout" in message.lowercase()) "No answer from $peerId" else "Cannot connect to $peerId: $message")
                }
                synchronized(lock) { dial.text?.let { connectionPeers[connId] = it } }
                val nodeId = node().takeIf { it > 0L } ?: throw SyncException("The transport is closed")
                val streamReply = withContext(IrohDispatcher) {
                    bridge.command(nodeId, CommandCbor(t = "open_stream", connId = connId))
                }
                val streamId = streamReply.id
                if (streamReply.ok && streamId != null && streamId > 0L) {
                    val channel = IrohChannel(bridge, nodeId, streamId, connId, initialMaxFrame, { isLocalConnection(connId) }) {
                        removeStream(streamId)
                        release(peerId, opened)
                    }
                    registerStream(streamId, channel)
                    transferred = true
                    return channel
                }
                forget(peerId, opened)
                release(peerId, opened)
                transferred = true
            } finally {
                if (!transferred) release(peerId, opened)
            }
        }
        throw SyncException("Cannot open a channel to $peerId")
    }

    private fun isLocalConnection(connId: Long): Boolean = synchronized(lock) {
        val remoteId = connectionPeers[connId] ?: return@synchronized false
        remoteId in localPeerAddresses
    }

    private fun registerStream(streamId: Long, channel: IrohChannel) {
        val (buffered, closedEarly) = synchronized(lock) {
            streams[streamId] = channel
            val frames = pendingFrames.remove(streamId)
            val closed = pendingClosed.remove(streamId)
            if (closed) streams.remove(streamId)
            frames to closed
        }
        buffered?.forEach { channel.deliver(it) }
        if (closedEarly) channel.markRemoteClosed()
    }

    private fun removeStream(streamId: Long) {
        synchronized(lock) {
            streams.remove(streamId)
            pendingFrames.remove(streamId)
            pendingClosed.remove(streamId)
        }
    }

    private fun release(peerId: String, opened: Opened) {
        val close = synchronized(lock) {
            opened.channels--
            (opened.channels <= 0 && connections[peerId] === opened).also { if (it) connections.remove(peerId) }
        }
        if (close) closeConnection(opened)
    }

    private fun forget(peerId: String, opened: Opened) {
        synchronized(lock) { if (connections[peerId] === opened) connections.remove(peerId) }
        closeConnection(opened)
    }

    private fun closeConnection(opened: Opened) {
        val nodeId = node().takeIf { it > 0L } ?: return
        val connId = opened.number?.takeIf { it > 0L } ?: return
        synchronized(lock) { connectionPeers.remove(connId) }
        syncNativeBridge?.command(nodeId, CommandCbor(t = "close_connection", connId = connId))
    }

    private fun CoroutineScope.pumpEvents(bridge: SyncNativeBridge, nodeId: Long) {
        try {
            while (isActive) {
                val event = bridge.nextEvent(nodeId, SLICE_MS) ?: continue
                when (event.t) {
                    "incoming_connection" -> {
                        val connId = event.connId ?: continue
                        val remoteId = event.remoteId ?: continue
                        synchronized(lock) { connectionPeers[connId] = remoteId }
                    }
                    "incoming_stream" -> {
                        val connId = event.connId ?: continue
                        val streamId = event.streamId ?: continue
                        val channel = IrohChannel(bridge, nodeId, streamId, connId, initialMaxFrame, { isLocalConnection(connId) }) {
                            removeStream(streamId)
                        }
                        registerStream(streamId, channel)
                        if (accepted.trySend(channel).isFailure) channel.close()
                    }
                    "frame" -> {
                        val streamId = event.streamId ?: continue
                        val bytes = event.bytes ?: ByteArray(0)
                        val channel = synchronized(lock) {
                            streams[streamId] ?: run {
                                pendingFrames.getOrPut(streamId) { mutableListOf() }.add(bytes)
                                null
                            }
                        }
                        channel?.deliver(bytes)
                    }
                    "stream_closed", "stream_error" -> {
                        val streamId = event.streamId ?: continue
                        val channel = synchronized(lock) {
                            streams.remove(streamId) ?: run {
                                pendingClosed.add(streamId)
                                null
                            }
                        }
                        channel?.markRemoteClosed()
                    }
                    "connection_closed" -> {
                        val connId = event.connId ?: continue
                        synchronized(lock) {
                            connectionPeers.remove(connId)
                            val stale = connections.entries.filter { it.value.number == connId }.map { it.key }
                            stale.forEach { connections.remove(it) }
                        }
                    }
                    "node_closed" -> return
                }
            }
        } finally {
            val active = synchronized(lock) {
                streams.values.toList().also { streams.clear() }
            }
            active.forEach { it.markRemoteClosed() }
        }
    }

    /** Destroys the unified native node, its connections, and its streams. */
    override fun close() {
        eventPump?.cancel()
        eventPump = null
        accepted.close()
        val (nodeId, activeStreams) = synchronized(lock) {
            connections.clear()
            connectionPeers.clear()
            localPeerAddresses.clear()
            boundPort = null
            pendingFrames.clear()
            pendingClosed.clear()
            val s = streams.values.toList()
            streams.clear()
            (node.also { node = 0L }) to s
        }
        activeStreams.forEach { it.markRemoteClosed() }
        if (nodeId > 0L) syncNativeBridge?.nodeDestroy(nodeId)
    }

    private fun bridge(): SyncNativeBridge = syncNativeBridge ?: throw SyncException("No native sync bridge on this platform")

    public companion object {
        /** The name of this transport in the addresses of the devices and of the invitations. */
        public const val NAME: String = "iroh"

        /** Initial pre-auth per-stream frame limit enforced on production connections before `WireHello`. */
        internal const val PRE_AUTH_MAX_FRAME: Int = 64 * 1024

        /** The protocol ALPN the endpoints answer for unified v2 wire negotiation. */
        internal val ALPN: String = SYNC_ALPN

        /** Non-secret default identity placeholder until Phase 3 wires OpenMLS persistent storage. */
        private val NODE_CREDENTIAL_IDENTITY: ByteArray = "pageboard-node".encodeToByteArray()

        /** Whether the unified native bridge is available on this platform. */
        public val isAvailable: Boolean get() = syncNativeBridge != null
    }
}
