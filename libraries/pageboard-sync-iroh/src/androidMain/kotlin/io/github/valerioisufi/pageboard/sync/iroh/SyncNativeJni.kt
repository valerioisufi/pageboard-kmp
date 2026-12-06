package io.github.valerioisufi.pageboard.sync.iroh

import android.content.Context
import android.util.Log
import io.github.valerioisufi.pageboard.platform.PageboardAndroid

/** Android JNI implementation of the 5-function unified sync bridge. */
internal object SyncNativeJni : SyncNativeBridge {
    external fun initAndroid(context: Context)
    external override fun nodeCreate(configCbor: ByteArray): ByteArray
    external override fun sendCommand(node: Long, cmdCbor: ByteArray): ByteArray
    external override fun pollEvent(node: Long, timeoutMs: Long): ByteArray?
    external override fun nodeDestroy(node: Long)
}

private const val TAG = "SyncNativeBridge"

internal actual fun loadSyncNativeBridge(): SyncNativeBridge? = try {
    System.loadLibrary("iroh_bridge")
    if (PageboardAndroid.isInitialized) {
        SyncNativeJni.initAndroid(PageboardAndroid.context)
    } else {
        Log.w(TAG, "PageboardAndroid.init(context) was not called: iroh cannot read system DNS servers")
    }
    SyncNativeJni
} catch (e: UnsatisfiedLinkError) {
    Log.e(TAG, "Failed loading libiroh_bridge.so: unified native sync unavailable", e)
    null
}
