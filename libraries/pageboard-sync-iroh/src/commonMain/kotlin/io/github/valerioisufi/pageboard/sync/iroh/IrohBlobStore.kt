package io.github.valerioisufi.pageboard.sync.iroh

import io.github.valerioisufi.pageboard.sync.BlobStore
import io.github.valerioisufi.pageboard.sync.protocol.ExperimentalSyncApi
import io.github.valerioisufi.pageboard.sync.protocol.SyncException
import kotlinx.coroutines.withContext

/**
 * Content-addressed BLAKE3 [BlobStore] backed by an [IrohTransport] native node and the
 * `pageboard/blobs/1` iroh ALPN.
 */
@ExperimentalSyncApi
public class IrohBlobStore internal constructor(
    private val nodeId: () -> Long
) : BlobStore {

    override suspend fun hash(bytes: ByteArray): String {
        val reply = exec(CommandCbor(t = "blob_hash", frame = bytes))
        return reply.text ?: throw SyncException("iroh blob_hash: missing digest")
    }

    override suspend fun put(bytes: ByteArray): String {
        val reply = exec(CommandCbor(t = "blob_put", frame = bytes))
        return reply.text ?: throw SyncException("iroh blob_put: missing digest")
    }

    override suspend fun has(hash: String): Boolean =
        exec(CommandCbor(t = "blob_has", label = hash)).active == true

    override suspend fun get(hash: String): ByteArray? {
        val reply = exec(CommandCbor(t = "blob_get", label = hash))
        return if (reply.active == true) reply.bytes else null
    }

    override suspend fun fetch(peerAddress: String, hash: String, timeoutMs: Long): ByteArray? {
        val id = requireNode()
        val bridge = requireBridge()
        val reply = withContext(IrohDispatcher) {
            bridge.command(id, CommandCbor(t = "blob_fetch", address = peerAddress, label = hash, timeoutMs = timeoutMs))
        }
        if (reply.ok) return reply.bytes
        if (reply.error == "blob not found") return null
        throw SyncException("iroh blob_fetch: ${reply.error ?: "failed"}")
    }

    private suspend fun exec(command: CommandCbor): CommandReplyCbor {
        val id = requireNode()
        val bridge = requireBridge()
        val reply = withContext(IrohDispatcher) { bridge.command(id, command) }
        if (!reply.ok) throw SyncException("iroh ${command.t}: ${reply.error ?: "failed"}")
        return reply
    }

    private fun requireNode(): Long = nodeId().takeIf { it > 0L } ?: throw SyncException("The transport is not started")

    private fun requireBridge(): SyncNativeBridge = syncNativeBridge ?: throw SyncException("No native sync bridge on this platform")
}
