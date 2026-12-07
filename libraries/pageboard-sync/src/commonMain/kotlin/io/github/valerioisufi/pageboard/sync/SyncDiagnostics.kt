package io.github.valerioisufi.pageboard.sync

import io.github.valerioisufi.pageboard.sync.protocol.ExperimentalSyncApi

/**
 * Structured telemetry hook invoked by [SyncEngine] for connection, handshake, and MLS group
 * lifecycle events (Pure Fabrication for diagnostics and logging without coupling to UI or stdio).
 */
@ExperimentalSyncApi
public interface SyncDiagnostics {
    /** Called after version/capability negotiation succeeds or fails for [documentId]. */
    public fun onHandshake(documentId: String, via: String?, wireVersion: Int, accepted: Boolean) {}

    /** Called when an MLS Welcome is issued or processed for [documentId]. */
    public fun onMlsWelcome(documentId: String, epoch: Int, issued: Boolean) {}

    /** Called when an MLS Commit advancing from [fromEpoch] is issued or applied for [documentId]. */
    public fun onMlsCommit(documentId: String, fromEpoch: Int, outcome: String) {}

    /** Called when an incoming frame or message is rejected for [documentId]. */
    public fun onFrameRejected(documentId: String, reason: String) {}

    /** Called when a connection for [documentId] closes. */
    public fun onLinkClosed(documentId: String, via: String?, reason: String?) {}

    public companion object {
        /** Default no-op [SyncDiagnostics] implementation. */
        public val NONE: SyncDiagnostics = object : SyncDiagnostics {}
    }
}
