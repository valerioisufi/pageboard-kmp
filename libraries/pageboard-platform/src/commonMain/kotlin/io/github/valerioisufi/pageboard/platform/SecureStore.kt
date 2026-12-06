package io.github.valerioisufi.pageboard.platform

/** Outcome of reading a secret from [SecureStore] (distinguishes absence from transient errors). */
public sealed interface SecureStoreResult {
    /** The secret was present and decoded as [value]. */
    public data class Found(val value: String) : SecureStoreResult

    /** No secret is stored under that name. */
    public data object NotFound : SecureStoreResult

    /** Reading the secret failed (e.g., locked keychain or transient keystore failure). */
    public data class Error(val cause: Throwable? = null, val message: String? = null) : SecureStoreResult
}

/**
 * Small secrets of the application (keys of services, the identity of the device), kept by the
 * system where it has a place for them: the Keychain on iOS, a key of the Android Keystore
 * encrypting them on Android; on the desktop a file of the data directory only its user can read.
 */
public expect object SecureStore {
    /** Reads the secret [name], distinguishing [SecureStoreResult.NotFound] from [SecureStoreResult.Error]. */
    public fun readResult(name: String): SecureStoreResult

    /** The secret [name], or `null` when there is none (or it cannot be read). */
    public fun read(name: String): String?

    /** Keeps [value] as the secret [name] (`null`: forgets it); whether it was kept. */
    public fun write(name: String, value: String?): Boolean
}
