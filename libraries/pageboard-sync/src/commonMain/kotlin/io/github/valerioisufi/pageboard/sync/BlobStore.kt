package io.github.valerioisufi.pageboard.sync

import io.github.valerioisufi.pageboard.sync.protocol.ExperimentalSyncApi
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Content-addressed BLAKE3 blob store for deduplicating and fetching immutable attachments and
 * resource payloads across documents and offline sync sessions.
 */
@ExperimentalSyncApi
public interface BlobStore {
    /** Computes the lowercase 64-character hex BLAKE3 digest of [bytes]. */
    public suspend fun hash(bytes: ByteArray): String

    /** Stores [bytes] by content digest, deduplicating identical payloads, and returns its hash. */
    public suspend fun put(bytes: ByteArray): String

    /** Returns whether the blob identified by [hash] is available locally. */
    public suspend fun has(hash: String): Boolean

    /** Reads and verifies the local blob identified by [hash], or returns `null` if absent. */
    public suspend fun get(hash: String): ByteArray?

    /**
     * Returns the blob identified by [hash] from local storage when cached, or fetches and verifies
     * it from [peerAddress] within [timeoutMs]; returns `null` if the peer reports it absent.
     */
    public suspend fun fetch(peerAddress: String, hash: String, timeoutMs: Long = 15_000L): ByteArray?
}

/**
 * Bridges content-addressed [BlobStore] deduplication with path-based [ResourceFiles] so
 * identical attachments across documents and offline visits are written and transferred once.
 */
@ExperimentalSyncApi
public class DeduplicatingBlobCache(
    private val files: ResourceFiles,
    private val blobs: BlobStore
) {
    private val mutex = Mutex()
    private val pathsByHash = mutableMapOf<String, String>()

    /**
     * Stores [bytes] in [blobs], reuses an existing local file with the same BLAKE3 digest if
     * still present in [files], or writes a new file with [extension]; returns `(hash, path)`.
     */
    public suspend fun putAndWrite(bytes: ByteArray, extension: String): Pair<String, String>? {
        val hash = blobs.put(bytes)
        mutex.withLock {
            val existing = pathsByHash[hash]
            if (existing != null && files.exists(existing)) {
                return hash to existing
            }
        }
        val written = files.write(bytes, extension) ?: return null
        mutex.withLock {
            val existing = pathsByHash[hash]
            if (existing != null && files.exists(existing)) {
                return hash to existing
            }
            pathsByHash[hash] = written
        }
        return hash to written
    }

    /**
     * Resolves a local file path for [hash] from cache, local [blobs] storage, or optionally
     * fetching from [peerAddress] and writing once with [extension]; returns `null` when unavailable.
     */
    public suspend fun resolveOrFetch(
        hash: String,
        extension: String,
        peerAddress: String? = null,
        timeoutMs: Long = 15_000L
    ): String? {
        mutex.withLock {
            val existing = pathsByHash[hash]
            if (existing != null && files.exists(existing)) {
                return existing
            }
        }
        val bytes = blobs.get(hash)
            ?: peerAddress?.let { blobs.fetch(it, hash, timeoutMs) }
            ?: return null
        val written = files.write(bytes, extension) ?: return null
        mutex.withLock {
            val existing = pathsByHash[hash]
            if (existing != null && files.exists(existing)) {
                return existing
            }
            pathsByHash[hash] = written
        }
        return written
    }
}
