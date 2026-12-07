package io.github.valerioisufi.pageboard.sync

import io.github.valerioisufi.pageboard.sync.protocol.DocumentKey
import io.github.valerioisufi.pageboard.sync.protocol.Invitation
import io.github.valerioisufi.pageboard.sync.protocol.MailboxKey
import io.github.valerioisufi.pageboard.sync.protocol.Membership
import io.github.valerioisufi.pageboard.sync.protocol.Placement
import io.github.valerioisufi.pageboard.sync.protocol.Role
import io.github.valerioisufi.pageboard.sync.protocol.SignedMembership
import io.github.valerioisufi.pageboard.sync.protocol.mailbox
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/**
 * An invitation to a document given by its owner: the secret of the link ([key], see
 * [Invitation]), the role of the devices joining with it and whether the owner approves each of
 * them first ([approval]). The owner forgets it to revoke it.
 */
@Serializable
public data class InvitationGrant(val id: String, val key: String, val role: Role, val approval: Boolean, val createdAt: Long)

/** A key of a document and its epoch (see [Membership.epoch]). */
@Serializable
public data class EpochKey(val epoch: Int, val key: String) {
    val documentKey: DocumentKey? get() = DocumentKey.decode(key)
}

/** An owner-issued MLS Commit advancing an epoch together with its signed membership. */
@Serializable
public data class SavedCommit(val commit: String, val membership: SignedMembership)

/**
 * What this device knows of a shared document (kept by [SharedDocuments]): its keys (the current
 * one and the previous ones, to give the new one to the devices still on them), its owner, the
 * last membership signed by it, the invitations (the owner's), the operations every device has
 * (for the compaction of the log, see [SyncEngine]).
 *
 * A device joining a document has its [joining] invitation only, until the owner admits it.
 */
@Serializable
public data class SharingState(
    val keys: List<EpochKey> = emptyList(),
    val owner: String = "",
    val membership: SignedMembership? = null,
    val invitations: List<InvitationGrant> = emptyList(),
    val joining: String? = null,
    val versions: Map<String, Map<String, Long>> = emptyMap(),
    /** This device was removed, or the owner stopped sharing the document. */
    val closed: Boolean = false,
    /**
     * The shared folder the document is shared through (see `docs/plans/shared-folders.md`), `null` for a
     * document shared on its own: its keys are derived from the ones of the folder, its owner and
     * membership are the folder's, and they change with the folder only (see `SpaceSharing`).
     */
    // Not written for a document shared on its own: its state stays as it was
    @OptIn(ExperimentalSerializationApi::class)
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val space: String? = null,
    /**
     * The other accesses of the document, when it has several (see [DocumentAccess] and
     * `docs/plans/shared-access.md`): this state is the first one (its own sharing, else its
     * innermost shared folder), the others are here. Not written when empty: a state of a
     * document with one access stays as it was, and a build of before reads the first access.
     */
    @OptIn(ExperimentalSerializationApi::class)
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val through: List<SharingState> = emptyList(),
    /**
     * Not an access of this device: the membership of another access of the document (its owner
     * and [membership] only, no key), learned to check the operations of its members (see
     * `docs/plans/shared-access.md`). Not written when false.
     */
    @OptIn(ExperimentalSerializationApi::class)
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val learned: Boolean = false,
    /** What anchors a membership [learned] of a shared folder, when a member put the item there ([Placement]). */
    @OptIn(ExperimentalSerializationApi::class)
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val placement: Placement? = null,
    /** Saved MLS commits keyed by `fromEpoch` (up to 32) so members behind on epoch can catch up. */
    @OptIn(ExperimentalSerializationApi::class)
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val commits: Map<Int, SavedCommit> = emptyMap(),
    /** Exported MLS mailbox root secrets (base64url encoded) indexed by epoch. */
    @OptIn(ExperimentalSerializationApi::class)
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val mailboxSecrets: Map<Int, String> = emptyMap()
) {
    /** The current key. */
    val key: DocumentKey? get() = keys.maxByOrNull { it.epoch }?.documentKey

    val epoch: Int get() = keys.maxOfOrNull { it.epoch } ?: 0

    /** The membership signed by the owner. */
    val members: Membership? get() = membership?.open(owner)

    /** The role of the device [device]. */
    internal fun roleOf(device: String): Role? = members?.memberOf(device)?.role

    /** Derives the [MailboxKey] for [epoch] using MLS mailbox secret if present, or fallback [DocumentKey]. */
    internal fun mailboxForEpoch(epoch: Int): MailboxKey? =
        mailboxSecrets[epoch]?.let(::decodeBase64Url)?.let { MailboxKey.fromSecret(it, owner) }
            ?: keys.firstOrNull { it.epoch == epoch }?.documentKey?.mailbox()

    public fun encode(): String = json.encodeToString(serializer(), this)

    public companion object {
        // As the membership: the stored states are read again by every version
        private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

        public fun decode(text: String): SharingState? = try {
            json.decodeFromString(serializer(), text)
        } catch (_: Exception) {
            null
        }
    }
}

@OptIn(ExperimentalEncodingApi::class)
internal fun encodeBase64Url(bytes: ByteArray): String =
    Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT).encode(bytes)

@OptIn(ExperimentalEncodingApi::class)
internal fun decodeBase64Url(text: String): ByteArray? =
    runCatching { Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT).decode(text) }.getOrNull()
