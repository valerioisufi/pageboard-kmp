package io.github.valerioisufi.pageboard.sync

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Metadata exposed by an active sync link for twin matching and routing queries. */
internal interface ManagedConnection {
    val documentId: String
    val space: Boolean
    val via: String?
    val opened: Boolean
    val authorized: Boolean
    val closed: Boolean
    val receivedAt: Long
    val peerDevice: String?
}

/**
 * Tracks active connections and resolves duplicate twins per `(documentId, space, via, device)`
 * tuple so separate accesses of the same document do not collide (GRASP Pure Fabrication).
 */
internal class ConnectionManager<L : ManagedConnection> {
    private val mutex = Mutex()
    private val links = mutableSetOf<L>()

    suspend fun add(link: L) {
        mutex.withLock { links.add(link) }
    }

    suspend fun remove(link: L): Boolean = mutex.withLock { links.remove(link) }

    suspend fun all(): List<L> = mutex.withLock { links.toList() }

    suspend fun ofDocument(documentId: String): List<L> = mutex.withLock {
        links.filter { it.documentId == documentId }
    }

    suspend fun filter(predicate: (L) -> Boolean): List<L> = mutex.withLock { links.filter(predicate) }

    suspend fun firstOrNull(predicate: (L) -> Boolean): L? = mutex.withLock { links.firstOrNull(predicate) }

    suspend fun connectedDevices(sharingId: String, space: Boolean): Set<String> = mutex.withLock {
        links.filter { it.documentId == sharingId && it.authorized && !it.closed && it.space == space && it.via == null }
            .mapNotNullTo(HashSet()) { it.peerDevice }
    }

    /**
     * Finds an existing authorized twin connection matching [candidate]'s exact access scope
     * `(documentId, space, via)` and peer device [otherDevice].
     */
    suspend fun findTwin(candidate: L, otherDevice: String): L? = mutex.withLock {
        links.firstOrNull {
            it !== candidate &&
                it.documentId == candidate.documentId &&
                it.space == candidate.space &&
                it.via == candidate.via &&
                it.authorized &&
                it.peerDevice == otherDevice
        }
    }

    /**
     * Picks the deterministic connection to close when both peers connected simultaneously for the
     * same access: the one opened by the peer with the lexicographically greater public key, or the
     * newer link when this device opened both.
     */
    fun surplusOf(candidate: L, twin: L, ownDevice: String, otherDevice: String): L? {
        fun openerOf(link: L) = if (link.opened) ownDevice else otherDevice
        return when {
            openerOf(candidate) != openerOf(twin) -> if (openerOf(candidate) == minOf(ownDevice, otherDevice)) twin else candidate
            candidate.opened -> candidate
            else -> null
        }
    }
}
