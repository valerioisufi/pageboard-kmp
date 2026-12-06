package io.github.valerioisufi.pageboard.sync.iroh

import io.github.valerioisufi.pageboard.sync.protocol.MAX_FRAME_SIZE
import io.github.valerioisufi.pageboard.sync.protocol.Route
import io.github.valerioisufi.pageboard.sync.protocol.SyncChannel
import io.github.valerioisufi.pageboard.sync.protocol.SyncException
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** Dispatcher for blocking calls to [SyncNativeBridge]. */
internal val IrohDispatcher: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(256)

/** Poll/send slice duration in milliseconds so cancelled coroutines yield promptly. */
internal const val SLICE_MS: Long = 250L

/**
 * A framed QUIC stream on an iroh [connection] driven by [SyncNativeBridge] events.
 * Incoming frames and close signals arrive asynchronously via [deliver] and [markRemoteClosed].
 */
internal class IrohChannel(
    private val bridge: SyncNativeBridge,
    private val node: Long,
    internal val streamId: Long,
    private val connection: Long,
    initialMaxFrame: Int,
    private val isLocalPeer: () -> Boolean,
    private val onClose: () -> Unit = {}
) : SyncChannel {
    private val lock = SynchronizedObject()
    private val incomingFrames = Channel<ByteArray>(Channel.UNLIMITED)
    private var closed = false
    private var currentMaxFrame = initialMaxFrame

    internal fun deliver(bytes: ByteArray) {
        val active = synchronized(lock) { !closed }
        if (active) incomingFrames.trySend(bytes)
    }

    internal fun markRemoteClosed() {
        incomingFrames.close()
    }

    override suspend fun send(frame: ByteArray): Unit = withContext(IrohDispatcher) {
        while (true) {
            ensureActive()
            if (synchronized(lock) { closed }) throw SyncException("The connection is closed")
            val reply = bridge.command(node, CommandCbor(t = "send_frame", streamId = streamId, frame = frame, timeoutMs = SLICE_MS))
            if (reply.ok) return@withContext
            val error = reply.error ?: "closed"
            if (error == "send timeout") continue
            if (error == "stream closed" || error == "unknown stream" || error == "node closed") {
                throw SyncException("The connection is closed")
            }
            throw SyncException("The connection failed: $error")
        }
    }

    override suspend fun receive(maxSize: Int): ByteArray? {
        val limit = maxSize.coerceIn(1, MAX_FRAME_SIZE)
        val shouldUpdate = synchronized(lock) {
            if (closed) return null
            (limit != currentMaxFrame).also { if (it) currentMaxFrame = limit }
        }
        if (shouldUpdate) {
            withContext(IrohDispatcher) {
                bridge.command(node, CommandCbor(t = "set_stream_max_frame", streamId = streamId, maxSize = limit.toLong()))
            }
        }
        val frame = incomingFrames.receiveCatching().getOrNull() ?: return null
        if (frame.size > maxSize) {
            close()
            return null
        }
        return frame
    }

    override val route: Route
        get() {
            val reply = bridge.command(node, CommandCbor(t = "connection_stats", connId = connection))
            if (!reply.ok) return Route.UNKNOWN
            return when (reply.pathKind) {
                1 -> if (isLocalPeer()) Route.LOCAL_NETWORK else Route.INTERNET_DIRECT
                2 -> Route.INTERNET_RELAYED
                else -> Route.UNKNOWN
            }
        }

    /** The bytes of the connection of this channel and its path now, or `null` once closed. */
    fun stats(): LinkStats? = LinkStats.of(bridge, node, connection)

    override fun close() {
        val first = synchronized(lock) { !closed.also { closed = true } }
        if (!first) return
        incomingFrames.close()
        bridge.command(node, CommandCbor(t = "close_stream", streamId = streamId))
        onClose()
    }
}
