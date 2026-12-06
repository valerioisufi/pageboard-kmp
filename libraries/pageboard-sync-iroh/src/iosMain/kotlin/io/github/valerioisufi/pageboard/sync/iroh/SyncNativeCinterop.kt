package io.github.valerioisufi.pageboard.sync.iroh

import io.github.valerioisufi.pageboard.sync.iroh.cinterop.PB_SYNC_CLOSED
import io.github.valerioisufi.pageboard.sync.iroh.cinterop.PB_SYNC_EVENT
import io.github.valerioisufi.pageboard.sync.iroh.cinterop.PB_SYNC_OK
import io.github.valerioisufi.pageboard.sync.iroh.cinterop.PB_SYNC_TIMEOUT
import io.github.valerioisufi.pageboard.sync.iroh.cinterop.PbSyncBytes
import io.github.valerioisufi.pageboard.sync.iroh.cinterop.pb_sync_bytes_free
import io.github.valerioisufi.pageboard.sync.iroh.cinterop.pb_sync_node_create
import io.github.valerioisufi.pageboard.sync.iroh.cinterop.pb_sync_node_destroy
import io.github.valerioisufi.pageboard.sync.iroh.cinterop.pb_sync_poll_event
import io.github.valerioisufi.pageboard.sync.iroh.cinterop.pb_sync_send_command
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.readBytes
import kotlinx.cinterop.readValue
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.usePinned
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.encodeToByteArray

/** iOS cinterop implementation of the 5-function unified sync bridge. */
@OptIn(ExperimentalForeignApi::class, ExperimentalSerializationApi::class)
internal object SyncNativeCinterop : SyncNativeBridge {
    private val nodeClosedBytes: ByteArray by lazy {
        syncFfiCbor.encodeToByteArray(NodeEventCbor(t = "node_closed"))
    }

    override fun nodeCreate(configCbor: ByteArray): ByteArray = memScoped {
        val out = alloc<PbSyncBytes>()
        val code = if (configCbor.isEmpty()) {
            pb_sync_node_create(null, 0u, out.ptr)
        } else {
            configCbor.usePinned { pinned ->
                pb_sync_node_create(pinned.addressOf(0).reinterpret(), configCbor.size.convert(), out.ptr)
            }
        }
        if (code != PB_SYNC_OK) {
            return@memScoped syncFfiCbor.encodeToByteArray(NodeCreateReplyCbor(ok = false, error = "native create error $code"))
        }
        val bytes = out.data?.readBytes(out.length.toInt()) ?: ByteArray(0)
        pb_sync_bytes_free(out.readValue())
        bytes
    }

    override fun sendCommand(node: Long, cmdCbor: ByteArray): ByteArray = memScoped {
        val out = alloc<PbSyncBytes>()
        val code = if (cmdCbor.isEmpty()) {
            pb_sync_send_command(node.toULong(), null, 0u, out.ptr)
        } else {
            cmdCbor.usePinned { pinned ->
                pb_sync_send_command(node.toULong(), pinned.addressOf(0).reinterpret(), cmdCbor.size.convert(), out.ptr)
            }
        }
        if (code != PB_SYNC_OK) {
            return@memScoped syncFfiCbor.encodeToByteArray(CommandReplyCbor(ok = false, error = "native command error $code"))
        }
        val bytes = out.data?.readBytes(out.length.toInt()) ?: ByteArray(0)
        pb_sync_bytes_free(out.readValue())
        bytes
    }

    override fun pollEvent(node: Long, timeoutMs: Long): ByteArray? = memScoped {
        val out = alloc<PbSyncBytes>()
        when (pb_sync_poll_event(node.toULong(), timeoutMs, out.ptr)) {
            PB_SYNC_EVENT -> {
                val bytes = out.data?.readBytes(out.length.toInt()) ?: ByteArray(0)
                pb_sync_bytes_free(out.readValue())
                bytes
            }
            PB_SYNC_CLOSED -> nodeClosedBytes
            PB_SYNC_TIMEOUT -> null
            else -> nodeClosedBytes
        }
    }

    override fun nodeDestroy(node: Long) {
        pb_sync_node_destroy(node.toULong())
    }
}

internal actual fun loadSyncNativeBridge(): SyncNativeBridge? = SyncNativeCinterop
