package io.github.valerioisufi.pageboard.sync

import io.github.valerioisufi.pageboard.sync.protocol.ExperimentalSyncApi

/**
 * Account-agnostic bearer token provider for multi-tenant relay and mailbox deployments.
 *
 * Applications with their own user registration and login system supply short-lived scoped tokens
 * (for example JWTs minted by their backend) for [AUDIENCE_RELAY] and [AUDIENCE_MAILBOX] without
 * coupling device-level document E2EE keys to user accounts.
 */
@ExperimentalSyncApi
public fun interface SyncTokenProvider {
    /** Returns the current bearer token for [audience], or `null` when unauthenticated. */
    public suspend fun token(audience: String): String?

    public companion object {
        /** Audience requested when opening a connection through an iroh relay server. */
        public const val AUDIENCE_RELAY: String = "relay"

        /** Audience requested when opening a session with a `mailbox_store` server. */
        public const val AUDIENCE_MAILBOX: String = "mailbox"

        /** Wraps an optional static shared [token] as a [SyncTokenProvider], or `null` when empty. */
        public fun static(token: String?): SyncTokenProvider? =
            token?.trim()?.takeIf { it.isNotEmpty() }?.let { fixed -> SyncTokenProvider { fixed } }
    }
}
