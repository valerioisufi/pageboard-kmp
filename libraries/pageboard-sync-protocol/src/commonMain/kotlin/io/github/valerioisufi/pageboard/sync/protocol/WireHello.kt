package io.github.valerioisufi.pageboard.sync.protocol

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.cbor.Cbor

/**
 * Legacy protocol version carried on CRDT and mailbox metadata while offline group secrets
 * transition to MLS epoch exports.
 */
public const val PROTOCOL_VERSION: Int = 8

/** Current wire framing version exchanged on [WireHello]. */
public const val WIRE_VERSION: Int = 2

/** Minimum supported wire framing version on [WireHello]. */
public const val MIN_WIRE_VERSION: Int = 2

/** Transport ALPN identifier for unified `iroh` sync connections. */
public const val SYNC_ALPN: String = "pageboard/sync/v2"

/**
 * First handshake frame exchanged in both directions after `iroh` QUIC/TLS 1.3 transport
 * setup completes: identifies the document or space routing [tag], negotiates the wire framing
 * range (`[minWireVersion, maxWireVersion]`), and advertises supported optional [capabilities].
 */
@OptIn(ExperimentalSyncApi::class)
@Serializable
public data class WireHello(
    public val minWireVersion: Int = WIRE_VERSION,
    public val maxWireVersion: Int = WIRE_VERSION,
    public val tag: String,
    public val capabilities: Set<String> = emptySet()
) {
    /**
     * Negotiates the highest mutually supported wire version with [other], or `null` when
     * the version ranges are disjoint or invalid.
     */
    public fun negotiate(other: WireHello): Int? {
        if (minWireVersion > maxWireVersion || other.minWireVersion > other.maxWireVersion) return null
        val low = maxOf(minWireVersion, other.minWireVersion)
        val high = minOf(maxWireVersion, other.maxWireVersion)
        return high.takeIf { low <= high && high >= MIN_WIRE_VERSION && low <= WIRE_VERSION }
    }

    /** Serializes this hello frame to CBOR. */
    @OptIn(ExperimentalSerializationApi::class)
    public fun encode(): ByteArray = cbor.encodeToByteArray(serializer(), this)

    public companion object {
        /** Maximum byte length accepted for an unauthenticated [WireHello] frame. */
        public const val MAX_SIZE: Int = 1024

        private const val MAX_NESTING: Int = 4

        @OptIn(ExperimentalSerializationApi::class)
        private val cbor = Cbor {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }

        /**
         * Decodes [bytes] as a [WireHello] after checking [MAX_SIZE] and CBOR nesting bounds,
         * returning `null` if oversized, malformed, or deeply nested.
         */
        @OptIn(ExperimentalSerializationApi::class)
        public fun decode(bytes: ByteArray): WireHello? {
            if (bytes.size > MAX_SIZE || !cborNestsWithin(bytes, MAX_NESTING)) return null
            return try {
                cbor.decodeFromByteArray(serializer(), bytes)
            } catch (_: Exception) {
                null
            }
        }
    }
}
