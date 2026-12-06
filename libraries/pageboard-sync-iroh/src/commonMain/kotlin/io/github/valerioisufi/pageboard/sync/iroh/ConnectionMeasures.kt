package io.github.valerioisufi.pageboard.sync.iroh

import io.github.valerioisufi.pageboard.sync.ConnectionMeasure
import io.github.valerioisufi.pageboard.sync.protocol.ExperimentalSyncApi
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** [this] measure with the steps given changed, and the bytes and the path of [stats] when read. */
@OptIn(ExperimentalSyncApi::class)
internal fun ConnectionMeasure.with(
    device: String = this.device,
    openMs: Long? = this.openMs,
    authorizedMs: Long? = this.authorizedMs,
    directMs: Long? = this.directMs,
    closedMs: Long? = this.closedMs,
    error: String? = this.error,
    stats: LinkStats? = null
): ConnectionMeasure = ConnectionMeasure(
    device, documentId, askedAt, openMs, authorizedMs, directMs, closedMs, error,
    relaySent = stats?.relaySent ?: relaySent,
    relayReceived = stats?.relayReceived ?: relayReceived,
    directSent = stats?.directSent ?: directSent,
    directReceived = stats?.directReceived ?: directReceived,
    rttMs = stats?.rttMs ?: rttMs,
    isDirect = stats?.isDirect ?: isDirect
)

/** The bytes of a connection and the path it takes now, read from the native node. */
internal class LinkStats(
    val relaySent: Long,
    val relayReceived: Long,
    val directSent: Long,
    val directReceived: Long,
    val rttMs: Long,
    val isDirect: Boolean
) {
    companion object {
        /** The statistics of [connection] on [node], or `null` once closed. */
        fun of(bridge: SyncNativeBridge, node: Long, connection: Long): LinkStats? {
            if (node <= 0L || connection <= 0L) return null
            val reply = bridge.command(node, CommandCbor(t = "connection_stats", connId = connection))
            if (!reply.ok) return null
            return LinkStats(
                relaySent = reply.relaySent ?: 0L,
                relayReceived = reply.relayReceived ?: 0L,
                directSent = reply.directSent ?: 0L,
                directReceived = reply.directReceived ?: 0L,
                rttMs = reply.rttMs ?: 0L,
                isDirect = reply.pathKind == 1
            )
        }
    }
}

/**
 * The measures of the last [capacity] connections this device opened (GRASP Pure Fabrication):
 * the oldest one dropped for a new one.
 */
@OptIn(ExperimentalSyncApi::class)
internal class ConnectionMeasures(private val capacity: Int = CAPACITY) {
    private val lock = SynchronizedObject()
    private var next = 0L
    private val entries = LinkedHashMap<Long, ConnectionMeasure>()
    private val state = MutableStateFlow<List<ConnectionMeasure>>(emptyList())

    /** The measures, the oldest first. */
    val all: StateFlow<List<ConnectionMeasure>> = state.asStateFlow()

    /** Starts the measure of a connection: its key, for [update]. */
    fun start(measure: ConnectionMeasure): Long = synchronized(lock) {
        val key = next++
        entries[key] = measure
        while (entries.size > capacity) entries.remove(entries.keys.first())
        publish()
        key
    }

    /** Changes the measure of [key], unless it was dropped meanwhile. */
    fun update(key: Long, change: (ConnectionMeasure) -> ConnectionMeasure) {
        synchronized(lock) {
            val measure = entries[key] ?: return
            entries[key] = change(measure)
            publish()
        }
    }

    private fun publish() {
        state.value = entries.values.toList()
    }

    companion object {
        const val CAPACITY = 64
    }
}
