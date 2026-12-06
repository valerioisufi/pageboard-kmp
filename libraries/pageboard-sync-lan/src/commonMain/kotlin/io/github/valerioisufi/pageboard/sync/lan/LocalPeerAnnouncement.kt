package io.github.valerioisufi.pageboard.sync.lan

/**
 * Local network mDNS / DNS-SD advertisement metadata for a peer using unified iroh transport.
 *
 * Only non-sensitive peer discovery metadata is broadcast (`v` wire version, `i` iroh endpoint
 * identifier, and truncated display `n` name): no plaintext document or folder identifiers are
 * ever placed in TXT records.
 */
public data class LocalPeerAnnouncement(
    /** The iroh endpoint identifier of the peer. */
    val endpointId: String,
    /** The display name announced by the peer (bounded to [MAX_NAME_LENGTH] characters). */
    val name: String,
    /** The highest sync wire version advertised by the peer. */
    val wireVersion: Int,
    /** The local UDP port the peer is listening on. */
    val port: Int,
    /** The local IP/host where [port] was discovered, or blank before resolution. */
    val host: String = ""
) {
    /** Encodes this announcement into TXT attributes without plaintext document tags. */
    public fun toTxtAttributes(): Map<String, String> = mapOf(
        ATTR_VERSION to wireVersion.toString(),
        ATTR_ENDPOINT_ID to endpointId,
        ATTR_NAME to name.trim().take(MAX_NAME_LENGTH)
    )

    /**
     * Formats an iroh direct address string (`<endpointId> <host>:<port>`) suitable for
     * `MemoryLookup` and dialing, or returns [endpointId] if host/port are unavailable.
     */
    public fun toIrohAddress(): String {
        val trimmedHost = host.trim()
        if (trimmedHost.isEmpty() || port <= 0) return endpointId
        val socket = if (':' in trimmedHost && !trimmedHost.startsWith('[')) "[$trimmedHost]:$port" else "$trimmedHost:$port"
        return "$endpointId $socket"
    }

    public companion object {
        /** Maximum length allowed for an announced peer display name in TXT records. */
        public const val MAX_NAME_LENGTH: Int = 60

        private const val MAX_ENDPOINT_ID_LENGTH = 128
        private const val ATTR_VERSION = "v"
        private const val ATTR_ENDPOINT_ID = "i"
        private const val ATTR_NAME = "n"

        /**
         * Parses a [LocalPeerAnnouncement] from a discovered [LanService], returning `null` if the
         * host, port, wire version, or endpoint identifier is missing or malformed.
         */
        public fun fromService(service: LanService): LocalPeerAnnouncement? {
            if (service.host.isBlank() || service.port !in 1..65_535) return null
            val version = service.attributes[ATTR_VERSION]?.toIntOrNull()?.takeIf { it > 0 } ?: return null
            val endpointId = service.attributes[ATTR_ENDPOINT_ID]?.trim()
                ?.takeIf { it.isNotEmpty() && it.length <= MAX_ENDPOINT_ID_LENGTH && it.all(::isAsciiIdentifierChar) }
                ?: return null
            val name = service.attributes[ATTR_NAME].orEmpty().trim().take(MAX_NAME_LENGTH)
            return LocalPeerAnnouncement(
                endpointId = endpointId,
                name = name,
                wireVersion = version,
                port = service.port,
                host = service.host.trim()
            )
        }

        private fun isAsciiIdentifierChar(c: Char): Boolean = c in '!'..'~'
    }
}
