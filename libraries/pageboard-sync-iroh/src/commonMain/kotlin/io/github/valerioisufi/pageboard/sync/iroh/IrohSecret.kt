package io.github.valerioisufi.pageboard.sync.iroh

import dev.whyoleg.cryptography.random.CryptographyRandom
import io.github.valerioisufi.pageboard.platform.SecureStore
import io.github.valerioisufi.pageboard.platform.SecureStoreResult
import kotlin.io.encoding.Base64

/**
 * The key of the connections of this device (an Ed25519 secret key of 32 bytes): its public key
 * is the identifier the other devices reach it by. It is apart from the `DeviceIdentity`, which
 * every device checks inside the connection (see `SyncEngine`): the key of the connections
 * proves nothing about who the device is.
 */
public class IrohSecret private constructor(internal val bytes: ByteArray) {

    override fun toString(): String = "IrohSecret"

    public companion object {
        private const val SECRET_NAME = "pageboard-sync-iroh-key"
        private const val SIZE = 32

        /** A new key. */
        public fun generate(): IrohSecret = IrohSecret(CryptographyRandom.nextBytes(SIZE))

        /** The key of this device, kept in the [SecureStore] (made the first time). */
        public fun ofThisDevice(): IrohSecret {
            when (val result = SecureStore.readResult(SECRET_NAME)) {
                is SecureStoreResult.Found -> {
                    val decoded = runCatching { Base64.decode(result.value) }.getOrNull()?.takeIf { it.size == SIZE }
                        ?: throw IllegalStateException("Stored iroh secret is unreadable")
                    return IrohSecret(decoded)
                }
                is SecureStoreResult.Error -> throw IllegalStateException(
                    "Cannot read iroh secret: ${result.message}",
                    result.cause
                )
                SecureStoreResult.NotFound -> Unit
            }
            return generate().also { SecureStore.write(SECRET_NAME, Base64.encode(it.bytes)) }
        }
    }
}
