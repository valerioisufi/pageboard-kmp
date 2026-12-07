package io.github.valerioisufi.pageboard.sync.protocol

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.cbor.Cbor

/** Member identity and signature key inside an MLS group ([MlsGroupSummary]). */
@ExperimentalSyncApi
public class MlsGroupMember(
    public val identity: ByteArray,
    public val signatureKey: ByteArray
) {
    override fun equals(other: Any?): Boolean =
        other is MlsGroupMember && identity.contentEquals(other.identity) && signatureKey.contentEquals(other.signatureKey)

    override fun hashCode(): Int = 31 * identity.contentHashCode() + signatureKey.contentHashCode()
}

/** Snapshot of an MLS group's epoch, authenticated extension, active members, and active status. */
@ExperimentalSyncApi
public class MlsGroupSummary(
    public val groupId: ByteArray,
    public val epoch: Long,
    public val extension: ByteArray,
    public val members: List<MlsGroupMember>,
    public val active: Boolean
)

/** Result of adding a member via [MlsGroupService.addMember]. */
@ExperimentalSyncApi
public class MlsAddResult(
    public val commit: ByteArray,
    public val welcome: ByteArray,
    public val summary: MlsGroupSummary
)

/** Result of advancing an MLS group via [MlsGroupService.removeMember] or [MlsGroupService.updateExtension]. */
@ExperimentalSyncApi
public class MlsCommitResult(
    public val commit: ByteArray,
    public val summary: MlsGroupSummary
)

/** Result of processing an incoming MLS protocol message via [MlsGroupService.processMessage]. */
@ExperimentalSyncApi
public sealed interface MlsProcessed {
    /** Decrypted application message authenticated by [senderIdentity] at [epoch]. */
    @ExperimentalSyncApi
    public class Application(
        public val senderIdentity: ByteArray,
        public val senderKey: ByteArray,
        public val epoch: Long,
        public val plaintext: ByteArray
    ) : MlsProcessed

    /** Verified group state transition committed at a new epoch. */
    @ExperimentalSyncApi
    public class Commit(
        public val summary: MlsGroupSummary,
        public val selfRemoved: Boolean
    ) : MlsProcessed

    /** Message was authored by this node and safely ignored. */
    @ExperimentalSyncApi
    public data object IgnoredOwnMessage : MlsProcessed
}

/**
 * Authenticated group metadata stored in an MLS group's `GroupContextExtensions` (`0xFF01`).
 */
@ExperimentalSyncApi
@Serializable
public data class MlsGroupExtension(
    val schemaVersion: Int = CURRENT_SCHEMA_VERSION,
    val membership: Membership
) {
    /** Encodes this extension payload as CBOR. */
    @OptIn(ExperimentalSerializationApi::class)
    public fun encode(): ByteArray = cbor.encodeToByteArray(serializer(), this)

    public companion object {
        /** Current schema version for [MlsGroupExtension] payloads. */
        public const val CURRENT_SCHEMA_VERSION: Int = 1

        private const val MAX_BYTES = 1_048_576
        private const val MAX_DEPTH = 16

        @OptIn(ExperimentalSerializationApi::class)
        private val cbor = Cbor { ignoreUnknownKeys = true }

        /** Decodes a bounded [MlsGroupExtension] payload, or returns `null` if malformed/unsupported. */
        @OptIn(ExperimentalSerializationApi::class)
        public fun decode(bytes: ByteArray): MlsGroupExtension? {
            if (bytes.isEmpty() || bytes.size > MAX_BYTES || !cborNestsWithin(bytes, MAX_DEPTH)) return null
            return try {
                cbor.decodeFromByteArray(serializer(), bytes).takeIf { it.schemaVersion == CURRENT_SCHEMA_VERSION }
            } catch (_: SerializationException) {
                null
            } catch (_: IllegalArgumentException) {
                null
            }
        }
    }
}

/**
 * Abstraction over RFC 9420 MLS group operations used by `SyncEngine` and `DocumentSharing`.
 *
 * Production uses `NativeMlsGroupService` (backed by OpenMLS in Rust with `mls.db` SQLite);
 * pure-Kotlin tests without the native bridge can use [InMemoryMlsGroupService].
 */
@ExperimentalSyncApi
public interface MlsGroupService {
    public fun createGroup(groupId: ByteArray, extension: ByteArray): MlsGroupSummary

    public fun generateKeyPackage(): ByteArray

    public fun addMember(groupId: ByteArray, keyPackage: ByteArray, extension: ByteArray? = null): MlsAddResult

    public fun removeMember(groupId: ByteArray, memberIdentity: ByteArray, extension: ByteArray? = null): MlsCommitResult

    public fun updateExtension(groupId: ByteArray, extension: ByteArray): MlsCommitResult

    public fun joinFromWelcome(welcome: ByteArray): MlsGroupSummary

    public fun encryptApplication(groupId: ByteArray, plaintext: ByteArray): ByteArray

    public fun processMessage(groupId: ByteArray, message: ByteArray, expectedCommitter: ByteArray? = null): MlsProcessed

    public fun exportSecret(groupId: ByteArray, label: String, context: ByteArray = ByteArray(0), length: Int = 32): ByteArray

    public fun groupInfo(groupId: ByteArray): MlsGroupSummary?

    public fun deleteGroup(groupId: ByteArray)

    public fun close()
}

private const val LABEL_EPOCH_KEY = "pageboard-epoch-v1"
private const val LABEL_MAILBOX_SECRET = "pageboard-mailbox-v1"

/** Canonical MLS group identifier derived from a Pageboard access identifier ([documentId] or [spaceId]). */
@ExperimentalSyncApi
public fun mlsGroupId(accessId: String): ByteArray =
    "pageboard-mls/group/v1|${accessId.length}:$accessId".encodeToByteArray()

/** Exports the symmetric [DocumentKey] for [groupId]'s current MLS epoch. */
@ExperimentalSyncApi
public fun MlsGroupService.exportEpochKey(groupId: ByteArray): DocumentKey =
    DocumentKey.of(exportSecret(groupId, LABEL_EPOCH_KEY, ByteArray(0), DocumentKey.SIZE))
        ?: throw SyncException("Invalid MLS epoch key length")

/** Exports the 32-byte mailbox root secret for [groupId]'s current MLS epoch. */
@ExperimentalSyncApi
public fun MlsGroupService.exportMailboxSecret(groupId: ByteArray): ByteArray =
    exportSecret(groupId, LABEL_MAILBOX_SECRET, ByteArray(0), DocumentKey.SIZE)

/** Derives a [MailboxKey] from [groupId]'s current MLS epoch. */
@ExperimentalSyncApi
public fun MlsGroupService.exportMailboxKey(groupId: ByteArray): MailboxKey =
    MailboxKey.fromSecret(exportMailboxSecret(groupId))
