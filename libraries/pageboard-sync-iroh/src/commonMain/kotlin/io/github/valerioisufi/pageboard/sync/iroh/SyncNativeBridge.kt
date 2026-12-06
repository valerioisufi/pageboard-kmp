package io.github.valerioisufi.pageboard.sync.iroh

/**
 * Five-function event-driven CBOR bridge to the unified Rust sync + OpenMLS node (`native/iroh-bridge`).
 *
 * Members remain public within an `internal` interface because JNI resolves unmangled method names.
 */
internal interface SyncNativeBridge {
    /** Creates a unified sync node from [configCbor] and returns an encoded [NodeCreateReplyCbor]. */
    fun nodeCreate(configCbor: ByteArray): ByteArray

    /** Executes one encoded [CommandCbor] against [node] and returns an encoded [CommandReplyCbor]. */
    fun sendCommand(node: Long, cmdCbor: ByteArray): ByteArray

    /** Waits up to [timeoutMs] for the next event on [node], returning `null` on timeout or an encoded [NodeEventCbor]. */
    fun pollEvent(node: Long, timeoutMs: Long): ByteArray?

    /** Destroys [node] and wakes any blocked [pollEvent] immediately. */
    fun nodeDestroy(node: Long)
}

/** Platform loader returning `null` when the native library is absent. */
internal expect fun loadSyncNativeBridge(): SyncNativeBridge?

/** Singleton native bridge instance for the current process, or `null` if unavailable. */
internal val syncNativeBridge: SyncNativeBridge? by lazy { loadSyncNativeBridge() }
