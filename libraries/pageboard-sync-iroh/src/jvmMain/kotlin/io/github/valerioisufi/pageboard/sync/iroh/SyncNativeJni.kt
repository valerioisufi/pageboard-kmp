package io.github.valerioisufi.pageboard.sync.iroh

import io.github.valerioisufi.pageboard.platform.JvmNativeLibraries

/** Desktop JVM JNI implementation of the 5-function unified sync bridge. */
internal object SyncNativeJni : SyncNativeBridge {
    external override fun nodeCreate(configCbor: ByteArray): ByteArray
    external override fun sendCommand(node: Long, cmdCbor: ByteArray): ByteArray
    external override fun pollEvent(node: Long, timeoutMs: Long): ByteArray?
    external override fun nodeDestroy(node: Long)
}

internal actual fun loadSyncNativeBridge(): SyncNativeBridge? =
    if (JvmNativeLibraries.load(SyncNativeJni::class.java, "iroh_bridge")) SyncNativeJni else null
