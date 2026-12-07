package io.github.valerioisufi.pageboard.sync

import io.github.valerioisufi.pageboard.platform.currentTimeMillis
import io.github.valerioisufi.pageboard.sync.protocol.DeviceIdentity
import io.github.valerioisufi.pageboard.sync.protocol.DocumentKey
import io.github.valerioisufi.pageboard.sync.protocol.Grant
import io.github.valerioisufi.pageboard.sync.protocol.InMemoryMlsGroupService
import io.github.valerioisufi.pageboard.sync.protocol.Invitation
import io.github.valerioisufi.pageboard.sync.protocol.Member
import io.github.valerioisufi.pageboard.sync.protocol.Membership
import io.github.valerioisufi.pageboard.sync.protocol.MlsGroupExtension
import io.github.valerioisufi.pageboard.sync.protocol.MlsGroupService
import io.github.valerioisufi.pageboard.sync.protocol.MlsProcessed
import io.github.valerioisufi.pageboard.sync.protocol.Placement
import io.github.valerioisufi.pageboard.sync.protocol.MembershipKind
import io.github.valerioisufi.pageboard.sync.protocol.Replica
import io.github.valerioisufi.pageboard.sync.protocol.Role
import io.github.valerioisufi.pageboard.sync.protocol.SignedMembership
import io.github.valerioisufi.pageboard.sync.protocol.SpaceRef
import io.github.valerioisufi.pageboard.sync.protocol.exportEpochKey
import io.github.valerioisufi.pageboard.sync.protocol.exportMailboxSecret
import io.github.valerioisufi.pageboard.sync.protocol.mlsGroupId
import kotlin.random.Random
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** What a connection is about, found by the tag of its first frame (see [DocumentSharing.match]). */
internal sealed interface TagMatch {
    val documentId: String
    val key: DocumentKey

    /**
     * The access of the document the connection is about (see [DocumentAccess]): the shared folder
     * it goes through, `null` for the document's own sharing (or the own sharing of a shared folder).
     */
    val via: String? get() = null

    /** A key of the document (of any epoch) through [via]: between members of that access. */
    data class Member(override val documentId: String, override val key: DocumentKey, override val via: String? = null) : TagMatch

    /** An invitation of this device, the owner: a device joining. */
    data class Grant(override val documentId: String, override val key: DocumentKey, val grant: InvitationGrant) : TagMatch

    /** The invitation this device joins with: to the owner. */
    data class Joining(override val documentId: String, override val key: DocumentKey, val invitation: Invitation) : TagMatch
}

/**
 * The sharing of the documents of this device (GRASP Information Expert of who may do what on
 * them): their keys, owners, memberships and invitations, kept by [shared]. The decisions of the
 * owner (admitting a device, its role, removing it, ending the sharing) are written and signed
 * here with [identity]; the memberships received are accepted only when signed by the owner.
 *
 * A document may be reached several ways ([DocumentAccess], see `docs/plans/shared-access.md`):
 * its own sharing and the shared folders it is in. Each change is of one access ([via]: the shared
 * folder, `null` for its own sharing), the others left as they are; what they give together (the
 * role of a device, who may write an operation) is their union ([unionOf]).
 */
/** Outcome of admitting a new member into an MLS-backed sharing group. */
internal data class AdmitOutcome(
    val state: SharingState,
    val fromEpoch: Int,
    val welcome: ByteArray,
    val commit: ByteArray?
)

/** Outcome of processing an incoming MLS Commit for an existing sharing group. */
internal sealed interface CommitOutcome {
    data class Advanced(val state: SharingState) : CommitOutcome
    data class Removed(val state: SharingState) : CommitOutcome
    data object DuplicateOrStale : CommitOutcome
    data object Rejected : CommitOutcome
}

internal class DocumentSharing(
    private val shared: SharedDocuments,
    val identity: DeviceIdentity,
    /** What the memberships kept here are of: documents, or shared folders (see [SpaceSharing]). */
    private val kind: MembershipKind = MembershipKind.DOCUMENT,
    private val mls: MlsGroupService = InMemoryMlsGroupService(identity)
) {
    private val mutex = Mutex()
    private val groupMutex = Mutex()
    private var cache: MutableMap<String, DocumentAccess>? = null
    private val joiningInvitations = mutableMapOf<String, Invitation>()

    /** The memberships of every access of each document (under [mutex]), each signature checked once, when it changes. */
    private val opened = mutableMapOf<String, Map<String?, Membership>>()

    /** The memberships learned of the accesses this device is not in (under [mutex]), checked once too. */
    private val learnedOpened = mutableMapOf<String, Map<String?, Membership>>()

    private val membershipsState = MutableStateFlow<Map<String, Membership>>(emptyMap())

    /**
     * The memberships of the shared documents, by document: of its own sharing, else of its
     * innermost shared folder (every one: [unionOf], [allMemberships]).
     */
    val memberships: StateFlow<Map<String, Membership>> = membershipsState.asStateFlow()

    private val changedFlow = MutableSharedFlow<String>(extraBufferCapacity = 64)

    /** Documents whose keys or invitations changed (what to announce and connect with). */
    val changed: SharedFlow<String> = changedFlow

    val device: String get() = identity.publicKey

    private suspend fun accesses(): MutableMap<String, DocumentAccess> =
        cache ?: shared.all().mapValuesTo(mutableMapOf()) { DocumentAccess.decode(it.value) }.also { all ->
            cache = all
            for ((documentId, access) in all) open(documentId, access)
            membershipsState.value = opened.mapNotNull { (id, memberships) -> memberships.values.firstOrNull()?.let { id to it } }.toMap()
        }

    /** The memberships of the accesses of [documentId] checked (each one is a signature to check). */
    private fun open(documentId: String, access: DocumentAccess?) {
        val memberships = access?.all?.mapNotNull { state -> state.members?.let { state.space to it } }?.toMap().orEmpty()
        if (memberships.isEmpty()) opened.remove(documentId) else opened[documentId] = memberships
        val learned = access?.learned?.mapNotNull { state -> state.members?.let { state.space to it } }?.toMap().orEmpty()
        if (learned.isEmpty()) learnedOpened.remove(documentId) else learnedOpened[documentId] = learned
    }

    /** Every access of [documentId], `null` when it is not shared. */
    suspend fun accessOf(documentId: String): DocumentAccess? = mutex.withLock { accesses()[documentId] }

    /** The access of [documentId] through [via] (`null`: its own sharing). */
    suspend fun stateOf(documentId: String, via: String?): SharingState? = mutex.withLock { accesses()[documentId]?.of(via) }

    /** The first access of [documentId]: its own sharing, else its innermost shared folder (the only one of a shared folder's own sharing). */
    suspend fun stateOf(documentId: String): SharingState? = mutex.withLock { accesses()[documentId]?.all?.firstOrNull() }

    /** Every document shared, with its accesses. */
    suspend fun allAccesses(): Map<String, DocumentAccess> = mutex.withLock { accesses().toMap() }

    /** The first access of every document shared (see [stateOf]). */
    suspend fun all(): Map<String, SharingState> = mutex.withLock { accesses().mapNotNull { (id, access) -> access.all.firstOrNull()?.let { id to it } }.toMap() }

    /** The accesses through the shared folder [spaceId], by document. */
    suspend fun through(spaceId: String): Map<String, SharingState> =
        mutex.withLock { accesses().mapNotNull { (id, access) -> access.of(spaceId)?.let { id to it } }.toMap() }

    /** The membership of the access of [documentId] through [via] (signed by its owner), its signature checked once. */
    suspend fun membershipOf(documentId: String, via: String?): Membership? = mutex.withLock {
        accesses()
        opened[documentId]?.get(via)
    }

    /** The membership of the first access of [documentId] (see [memberships]). */
    suspend fun membershipOf(documentId: String): Membership? = mutex.withLock {
        accesses()
        membershipsState.value[documentId]
    }

    /**
     * What the memberships of every access of [documentId] allow together, the ones learned of the
     * accesses this device is not in included; `null` when it has none.
     */
    suspend fun unionOf(documentId: String): UnionMembership? = mutex.withLock {
        accesses()
        val mine = opened[documentId] ?: return null
        val learned = learnedOpened[documentId].orEmpty()
        // A shared folder the document left: its members' operations taken up to where its owner said
        val own = mine[null] ?: learned[null]
        val ended = learned.mapNotNull { (via, membership) -> own?.spaces?.firstOrNull { it.space == via }?.writesUpTo?.let { membership to it } }.toMap()
        UnionMembership(mine.values.toList() + learned.values, ended)
    }

    /** The membership learned of the access of [documentId] through [via] this device is not in. */
    suspend fun learnedOf(documentId: String, via: String?): Membership? = mutex.withLock {
        accesses()
        learnedOpened[documentId]?.get(via)
    }

    /**
     * Keeps [signed] (by [owner]) as the membership of the access of [documentId] through [via]
     * this device is not in, when it is more recent than the one learned: what is learned is
     * anchored by the caller (see `SyncEngine.isAnchored`). Nothing for an access of this device.
     *
     * @return whether it was kept.
     */
    suspend fun learn(documentId: String, via: String?, owner: String, signed: SignedMembership, placement: Placement? = null): Boolean {
        val membership = signed.open(owner) ?: return false
        var kept = false
        edit(documentId) { access ->
            if (access.isEmpty || access.of(via) != null) return@edit access
            val before = access.learnedOf(via)?.members?.version ?: 0
            if (membership.version <= before) return@edit access
            kept = true
            access.with(SharingState(owner = owner, membership = signed, space = via, learned = true, placement = placement))
        }
        return kept
    }

    /** The membership of every access of every document. */
    suspend fun allMemberships(): List<Membership> = mutex.withLock {
        accesses()
        opened.values.flatMap { it.values }
    }

    /**
     * Changes the access of [documentId] through [via] by [transform] (`null`: that access no
     * more); the new one. The document is shared no more once it has no access left.
     */
    private suspend fun update(documentId: String, via: String?, transform: (SharingState?) -> SharingState?): SharingState? {
        var updated: SharingState? = null
        edit(documentId) { before ->
            updated = transform(before.of(via))?.let { if (it.space == via && !it.learned) it else it.copy(space = via, learned = false) }
            updated?.let { before.with(it) } ?: before.without(via)
        }
        return updated
    }

    /** Changes the accesses of [documentId] by [transform], and keeps them (the document shared no more once it has none). */
    private suspend fun edit(documentId: String, transform: (DocumentAccess) -> DocumentAccess) {
        val changed = mutex.withLock {
            val accesses = accesses()
            val before = accesses[documentId] ?: DocumentAccess()
            val access = transform(before)
            if (access === before || before.encode()?.encode() == access.encode()?.encode()) return@withLock false
            // The memberships of this document only checked again
            open(documentId, access)
            val memberships = opened[documentId]
            val first = memberships?.values?.firstOrNull()
            membershipsState.value = if (first == null) membershipsState.value - documentId else membershipsState.value + (documentId to first)
            val kept = access.encode()
            if (kept == null) {
                accesses.remove(documentId)
                shared.remove(documentId)
            } else {
                accesses[documentId] = access
                // Read only when no access lets this device write
                val role = memberships?.values?.mapNotNull { it.memberOf(device)?.role }?.reduceOrNull(Role::higherOf)
                shared.save(documentId, kept, readOnly = role == Role.READER)
            }
            true
        }
        if (changed) changedFlow.tryEmit(documentId)
    }

    /** Saves every access of [documentId] again (e.g. the document received: kept with it). */
    suspend fun saveAgain(documentId: String) {
        mutex.withLock {
            val access = accesses()[documentId] ?: return
            val kept = access.encode() ?: return
            val role = opened[documentId]?.values?.mapNotNull { it.memberOf(device)?.role }?.reduceOrNull(Role::higherOf)
            shared.save(documentId, kept, readOnly = role == Role.READER)
        }
        changedFlow.tryEmit(documentId)
    }

    // ==========================================================
    // The owner
    // ==========================================================

    /** Generates a fresh serialized MLS KeyPackage for joining an access. */
    suspend fun generateKeyPackage(): ByteArray = mls.generateKeyPackage()

    /** Shares [documentId] (this device becomes its owner, keeping any former replica [formerReplica]), unless it is shared already. */
    suspend fun share(documentId: String, formerReplica: String, name: String): SharingState = groupMutex.withLock {
        stateOf(documentId, null)?.takeIf { it.members != null }?.let { return@withLock it }
        val previous = formerReplica.takeIf { it.isNotEmpty() && !Replica.isDerived(it) }.orEmpty()
        val draft = Membership(
            documentId,
            owner = device,
            members = listOf(Member(device, previous, name, Role.OWNER)),
            keyHash = "",
            kind = kind
        )
        val gid = mlsGroupId(documentId)
        if (mls.groupInfo(gid) != null) mls.deleteGroup(gid)
        mls.createGroup(gid, MlsGroupExtension(membership = draft).encode())
        val key = mls.exportEpochKey(gid)
        val mailboxSecret = mls.exportMailboxSecret(gid)
        val membership = draft.copy(keyHash = key.hash)
        val created = SharingState(
            keys = listOf(EpochKey(1, key.encode())),
            mailboxSecrets = mapOf(1 to encodeBase64Url(mailboxSecret)),
            owner = device,
            membership = membership.signedBy(identity)
        )
        update(documentId, null) { state -> if (state?.members != null) state else created }!!
    }

    /** A new invitation to [documentId] (this device is its owner): devices joining as [role], approved first when [approval]. */
    suspend fun invite(documentId: String, role: Role, approval: Boolean): InvitationGrant? {
        val grant = InvitationGrant(newId(), DocumentKey.generate().encode(), role, approval, currentTimeMillis())
        val state = update(documentId, null) { state -> if (state?.owner != device) state else state.copy(invitations = state.invitations + grant) }
        return grant.takeIf { state?.invitations?.contains(grant) == true }
    }

    /** Revokes the invitation [grantId]: nobody joins with it anymore. */
    suspend fun revoke(documentId: String, grantId: String) {
        update(documentId, null) { state -> state?.copy(invitations = state.invitations.filter { it.id != grantId }) }
    }

    /** Admits the device [newDevice] (named [name]) as [role] using its MLS [keyPackage], advancing the epoch. */
    suspend fun admit(
        documentId: String,
        newDevice: String,
        name: String,
        role: Role,
        keyPackage: ByteArray
    ): AdmitOutcome? = groupMutex.withLock {
        if (keyPackage.isEmpty() || newDevice == device) return@withLock null
        var state = stateOf(documentId, null) ?: return@withLock null
        var membership = state.members?.takeIf { state.owner == device && state.space == null && !it.ended } ?: return@withLock null
        val gid = mlsGroupId(documentId)
        val info = mls.groupInfo(gid) ?: return@withLock null
        val newDeviceId = newDevice.encodeToByteArray()
        if (info.members.any { it.identity.contentEquals(newDeviceId) }) {
            val interimDraft = membership.copy(
                version = membership.version + 1,
                epoch = membership.epoch + 1,
                members = membership.members.filter { it.device != newDevice },
                keyHash = ""
            )
            val removed = mls.removeMember(gid, newDeviceId, MlsGroupExtension(membership = interimDraft).encode())
            state = applyOwnerMlsTransition(documentId, state, interimDraft, removed.commit) ?: return@withLock null
            membership = state.members ?: return@withLock null
        }
        val previousReplica = (membership.members + membership.removed)
            .lastOrNull { it.device == newDevice && it.replica.isNotEmpty() && !Replica.isDerived(it.replica) }
            ?.replica
            .orEmpty()
        val effectiveRole = role.takeIf { it != Role.OWNER } ?: Role.EDITOR
        val fromEpoch = state.epoch
        val nextDraft = membership.copy(
            version = membership.version + 1,
            epoch = membership.epoch + 1,
            members = membership.members.filter { it.device != newDevice } + Member(newDevice, previousReplica, name, effectiveRole),
            removed = membership.removed.filter { it.device != newDevice },
            keyHash = ""
        )
        val added = try {
            mls.addMember(gid, keyPackage, MlsGroupExtension(membership = nextDraft).encode())
        } catch (_: Exception) {
            return@withLock null
        }
        val nextState = applyOwnerMlsTransition(documentId, state, nextDraft, added.commit) ?: return@withLock null
        AdmitOutcome(nextState, fromEpoch, added.welcome, added.commit)
    }

    /**
     * Gives the device [target] the role [role]: made reader, its operations after
     * [derivedLastSequence] (and [formerLastSequence] under any former replica) are refused.
     */
    suspend fun setRole(
        documentId: String,
        target: String,
        role: Role,
        derivedLastSequence: Long,
        formerLastSequence: Long
    ): SharingState? = ownerMlsChange(documentId) { membership ->
        if (role == Role.OWNER || target == device) return@ownerMlsChange null
        membership.copy(
            members = membership.members.map {
                if (it.device != target) {
                    it
                } else {
                    val hasFormer = it.replica.isNotEmpty() && !Replica.isDerived(it.replica)
                    it.copy(
                        role = role,
                        writesUpTo = if (role == Role.READER && hasFormer) formerLastSequence else null,
                        deviceWritesUpTo = if (role == Role.READER) derivedLastSequence else null
                    )
                }
            }
        ).keepingGrantsOf(membership) { replica ->
            if (Replica.isDerived(replica)) derivedLastSequence else formerLastSequence
        }
    }

    /**
     * Gives [grants] to the members of [documentId] (this device is its owner). A member losing a
     * capability keeps what it did with it up to its last operation this device has
     * ([lastSequences], by replica: see [Grant.upTo]).
     */
    suspend fun setGrants(documentId: String, grants: List<Grant>, lastSequences: Map<String, Long>): SharingState? = ownerMlsChange(documentId) { membership ->
        membership.copy(grants = grants).keepingGrantsOf(membership) { lastSequences[it] ?: 0L }
    }

    /**
     * Names [ref] among the shared folders the item of [documentId] is in (this device is the owner
     * of its own sharing, see [Membership.spaces]): in place of the one of the same folder.
     */
    suspend fun nameSpace(documentId: String, ref: SpaceRef): SharingState? = ownerMlsChange(documentId) { membership ->
        if (ref in membership.spaces) return@ownerMlsChange null
        membership.copy(spaces = membership.spaces.filter { it.space != ref.space } + ref)
    }

    /** Keeps [placement], made by this device, with the own sharing of [documentId] (given with its membership to the folder it names). */
    suspend fun keepPlacement(documentId: String, placement: Placement) {
        update(documentId, null) { state -> state?.copy(placement = placement) }
    }

    /**
     * The members of [this] that held a capability in [before] and no longer do keep what they did
     * with it, up to their last operation ([lastSequenceOf]): its [Grant.upTo], the ones of before
     * kept.
     */
    private fun Membership.keepingGrantsOf(before: Membership, lastSequenceOf: (String) -> Long): Membership {
        var kept = grants
        for (capability in (before.grants + grants).map { it.capability }.distinct()) {
            val old = before.grantsOf(capability)
            val now = kept.filter { it.capability == capability }
            val lost = before.members.filter { member ->
                member.device != before.owner && old.any { it.covers(member) } &&
                    (members.firstOrNull { it.device == member.device }?.let { current -> now.none { it.covers(current) } } ?: true)
            }
            if (lost.isEmpty() && old.none { it.upTo.isNotEmpty() }) continue
            val upTo = mutableMapOf<String, Long>()
            for (grant in old + now) for ((replica, sequence) in grant.upTo) upTo[replica] = maxOf(upTo[replica] ?: 0L, sequence)
            for (member in lost) {
                val derived = Replica.of(member.device)
                upTo[derived] = maxOf(upTo[derived] ?: 0L, lastSequenceOf(derived))
                if (member.replica.isNotEmpty() && !Replica.isDerived(member.replica)) {
                    upTo[member.replica] = maxOf(upTo[member.replica] ?: 0L, lastSequenceOf(member.replica))
                }
            }
            // Kept on the first grant of the capability, or on one of its own when none is left
            val withUpTo = if (now.isEmpty()) listOf(Grant(capability, upTo = upTo)) else listOf(now.first().copy(upTo = upTo)) + now.drop(1).map { it.copy(upTo = emptyMap()) }
            kept = kept.filter { it.capability != capability } + withUpTo
        }
        return copy(grants = kept)
    }

    /**
     * Removes the device [target] (its operations after [derivedLastSequence], and [formerLastSequence]
     * under any former replica, refused) and makes a new key ([Membership.epoch]): it cannot follow
     * the document anymore.
     */
    suspend fun remove(documentId: String, target: String, derivedLastSequence: Long, formerLastSequence: Long): SharingState? =
        ownerMlsChange(documentId, removedTarget = target) { membership ->
            val member = membership.memberOf(target) ?: return@ownerMlsChange null
            if (target == device) return@ownerMlsChange null
            val hasFormer = member.replica.isNotEmpty() && !Replica.isDerived(member.replica)
            val removedMember = member.copy(
                writesUpTo = if (hasFormer) formerLastSequence else null,
                deviceWritesUpTo = derivedLastSequence
            )
            membership.copy(
                members = membership.members - member,
                removed = membership.removed + removedMember
            ).keepingGrantsOf(membership) { replica ->
                if (Replica.isDerived(replica)) derivedLastSequence else formerLastSequence
            }
        }

    /** Ends the sharing of [documentId] for every device (each one keeps its copy). */
    suspend fun end(documentId: String): SharingState? = ownerMlsChange(documentId) { it.copy(ended = true) }

    /** A change of the membership of the own sharing of [documentId] by its owner via MLS commit and signed membership. */
    private suspend fun ownerMlsChange(
        documentId: String,
        removedTarget: String? = null,
        transform: (Membership) -> Membership?
    ): SharingState? = groupMutex.withLock {
        val state = stateOf(documentId, null) ?: return@withLock null
        val membership = state.members?.takeIf { state.owner == device && state.space == null } ?: return@withLock null
        val transformed = transform(membership) ?: return@withLock null
        val gid = mlsGroupId(documentId)
        val info = mls.groupInfo(gid)
        if (info == null) {
            if (state.mailboxSecrets.isNotEmpty()) return@withLock null
            // Legacy pre-MLS state without MLS group state (used by pre-MLS migration tests)
            val newEpoch = if (removedTarget != null) membership.epoch + 1 else membership.epoch
            val newDocKey = if (removedTarget != null) DocumentKey.generate() else null
            val nextKeys = if (newDocKey != null) state.keys + EpochKey(newEpoch, newDocKey.encode()) else state.keys
            val activeKey = nextKeys.lastOrNull { it.epoch == newEpoch }?.documentKey
            val signedLegacy = transformed.copy(
                version = membership.version + 1,
                epoch = newEpoch,
                keyHash = activeKey?.hash ?: transformed.keyHash
            ).signedBy(identity)
            var saved = false
            val stored = update(documentId, null) { cur ->
                if (cur == null || cur.owner != device || cur.space != null) return@update cur
                saved = true
                cur.copy(membership = signedLegacy, keys = nextKeys)
            }
            return@withLock stored.takeIf { saved }
        }
        val nextDraft = transformed.copy(
            version = membership.version + 1,
            epoch = membership.epoch + 1,
            keyHash = ""
        )
        val extBytes = MlsGroupExtension(membership = nextDraft).encode()
        val targetBytes = removedTarget?.encodeToByteArray()
        val commit = if (targetBytes != null && info.members.any { it.identity.contentEquals(targetBytes) }) {
            mls.removeMember(gid, targetBytes, extBytes).commit
        } else {
            mls.updateExtension(gid, extBytes).commit
        }
        applyOwnerMlsTransition(documentId, state, nextDraft, commit)
    }

    private suspend fun applyOwnerMlsTransition(
        documentId: String,
        previous: SharingState,
        draft: Membership,
        commit: ByteArray?
    ): SharingState? {
        val gid = mlsGroupId(documentId)
        val key = mls.exportEpochKey(gid)
        val secret = mls.exportMailboxSecret(gid)
        val nextMembership = draft.copy(keyHash = key.hash)
        val signed = nextMembership.signedBy(identity)
        val prevEpoch = previous.epoch
        val hadOtherMember = previous.members?.members?.any { it.device != device } == true
        val updatedCommits = if (commit != null && hadOtherMember) {
            trimCommits(previous.commits + (prevEpoch to SavedCommit(encodeBase64Url(commit), signed)))
        } else {
            previous.commits
        }
        val nextKeys = previous.keys.filter { it.epoch != nextMembership.epoch } + EpochKey(nextMembership.epoch, key.encode())
        val nextSecrets = trimSecrets(previous.mailboxSecrets + (nextMembership.epoch to encodeBase64Url(secret)))
        var saved = false
        val stored = update(documentId, null) { state ->
            if (state == null || state.owner != device || state.space != null) return@update state
            saved = true
            state.copy(
                membership = signed,
                keys = nextKeys,
                mailboxSecrets = nextSecrets,
                commits = updatedCommits
            )
        }
        return stored.takeIf { saved }
    }

    private fun trimCommits(map: Map<Int, SavedCommit>): Map<Int, SavedCommit> =
        if (map.size <= MAX_COMMIT_HISTORY) map
        else map.entries.sortedByDescending { it.key }.take(MAX_COMMIT_HISTORY).associate { it.key to it.value }

    private fun trimSecrets(map: Map<Int, String>): Map<Int, String> =
        if (map.size <= MAX_COMMIT_HISTORY) map
        else map.entries.sortedByDescending { it.key }.take(MAX_COMMIT_HISTORY).associate { it.key to it.value }

    // ==========================================================
    // Received
    // ==========================================================

    /** Keeps [signed] for the access through [via] if it is more recent and signed by its owner: the new membership, otherwise `null`. */
    suspend fun adopt(documentId: String, via: String?, signed: SignedMembership): Membership? {
        var adopted: Membership? = null
        update(documentId, via) { state ->
            val membership = signed.open(state?.owner ?: return@update state) ?: return@update state
            if (!isOf(membership, documentId, state) || membership.version <= (state.members?.version ?: 0)) return@update state
            if (via == null && membership.epoch > state.epoch && !membership.ended && membership.memberOf(device) != null && state.mailboxSecrets.isNotEmpty()) {
                return@update state
            }
            adopted = membership
            state.copy(membership = signed)
        }
        return adopted
    }

    /** Joins [invitation] (the own sharing of its document): the owner admits this device when it reaches it. */
    suspend fun startJoining(invitation: Invitation) {
        mutex.withLock { joiningInvitations[invitation.documentId] = invitation }
        update(invitation.documentId, null) { state -> if (state?.members != null) state else SharingState(joining = invitation.toLink()) }
    }

    /** The owner [owner] admitted this device via an MLS [welcome] and signed [signed] membership. */
    suspend fun admittedFromWelcome(
        documentId: String,
        owner: String,
        welcome: ByteArray,
        signed: SignedMembership
    ): Membership? = groupMutex.withLock {
        val membership = signed.open(owner)?.takeIf {
            it.documentId == documentId && it.kind == kind && it.memberOf(device) != null
        } ?: return@withLock null
        val gid = mlsGroupId(documentId)
        if (mls.groupInfo(gid) != null) mls.deleteGroup(gid)
        val summary = try {
            mls.joinFromWelcome(welcome)
        } catch (_: Exception) {
            return@withLock null
        }
        if (!summary.groupId.contentEquals(gid)) {
            mls.deleteGroup(summary.groupId)
            return@withLock null
        }
        val ext = MlsGroupExtension.decode(summary.extension)
        if (ext == null || ext.membership != membership.copy(keyHash = "")) {
            mls.deleteGroup(gid)
            return@withLock null
        }
        val key = mls.exportEpochKey(gid)
        val secret = mls.exportMailboxSecret(gid)
        if (membership.keyHash.isNotEmpty() && key.hash != membership.keyHash) {
            mls.deleteGroup(gid)
            return@withLock null
        }
        mutex.withLock { joiningInvitations.remove(documentId) }
        update(documentId, null) {
            SharingState(
                keys = listOf(EpochKey(membership.epoch, key.encode())),
                mailboxSecrets = mapOf(membership.epoch to encodeBase64Url(secret)),
                owner = owner,
                membership = signed
            )
        }
        membership
    }

    /** Applies an owner-issued MLS [commit] advancing from [fromEpoch] with signed [signed] membership. */
    suspend fun applyMlsCommit(
        documentId: String,
        via: String?,
        fromEpoch: Int,
        commit: ByteArray,
        signed: SignedMembership
    ): CommitOutcome = groupMutex.withLock {
        if (via != null) return@withLock CommitOutcome.Rejected
        val state = stateOf(documentId, null) ?: return@withLock CommitOutcome.Rejected
        val signedMembership = signed.open(state.owner) ?: return@withLock CommitOutcome.Rejected
        if (!isOf(signedMembership, documentId, state)) return@withLock CommitOutcome.Rejected
        if (fromEpoch != state.epoch || signedMembership.epoch != fromEpoch + 1) {
            return@withLock if (fromEpoch < state.epoch || signedMembership.epoch > state.epoch + 1) {
                CommitOutcome.DuplicateOrStale
            } else {
                CommitOutcome.Rejected
            }
        }
        val gid = mlsGroupId(documentId)
        if (mls.groupInfo(gid) == null) return@withLock CommitOutcome.Rejected
        val processed = try {
            mls.processMessage(gid, commit, expectedCommitter = state.owner.encodeToByteArray())
        } catch (_: Exception) {
            return@withLock CommitOutcome.Rejected
        }
        when (processed) {
            is MlsProcessed.Commit -> {
                if (processed.selfRemoved) {
                    if (signedMembership.memberOf(device) != null && !signedMembership.ended) {
                        return@withLock CommitOutcome.Rejected
                    }
                    mls.deleteGroup(gid)
                    val nextState = update(documentId, null) { it?.copy(membership = signed) } ?: return@withLock CommitOutcome.Rejected
                    return@withLock CommitOutcome.Removed(nextState)
                }
                val ext = MlsGroupExtension.decode(processed.summary.extension)
                if (ext == null || ext.membership != signedMembership.copy(keyHash = "")) {
                    return@withLock CommitOutcome.Rejected
                }
                val key = mls.exportEpochKey(gid)
                val secret = mls.exportMailboxSecret(gid)
                if (signedMembership.keyHash.isNotEmpty() && key.hash != signedMembership.keyHash) {
                    return@withLock CommitOutcome.Rejected
                }
                val nextState = update(documentId, null) { current ->
                    if (current == null || current.epoch != fromEpoch) return@update current
                    current.copy(
                        membership = signed,
                        keys = current.keys.filter { it.epoch != signedMembership.epoch } + EpochKey(signedMembership.epoch, key.encode()),
                        mailboxSecrets = trimSecrets(current.mailboxSecrets + (signedMembership.epoch to encodeBase64Url(secret))),
                        commits = trimCommits(current.commits + (fromEpoch to SavedCommit(encodeBase64Url(commit), signed)))
                    )
                } ?: return@withLock CommitOutcome.DuplicateOrStale
                CommitOutcome.Advanced(nextState)
            }
            MlsProcessed.IgnoredOwnMessage -> CommitOutcome.DuplicateOrStale
            is MlsProcessed.Application -> CommitOutcome.Rejected
        }
    }

    /**
     * Keeps [state] as the access of [documentId] through the shared folder [SharingState.space]
     * (its keys, owner and membership the folder's), with what this device knows of its members'
     * operations ([SharingState.versions]) kept; the document's other accesses as they are.
     */
    suspend fun follow(documentId: String, state: SharingState): SharingState? {
        val via = state.space ?: return null
        // The same already (most of the time): nothing written
        stateOf(documentId, via)?.let { previous ->
            if (previous == state.copy(versions = previous.versions)) return previous
        }
        return update(documentId, via) { previous -> state.copy(versions = previous?.versions.orEmpty(), through = emptyList()) }
    }

    /** Whether [membership] is the one of [documentId]: its own, or the one of its shared folder. */
    private fun isOf(membership: Membership, documentId: String, state: SharingState): Boolean = when (val space = state.space) {
        null -> membership.documentId == documentId && membership.kind == kind
        else -> membership.documentId == space && membership.kind == MembershipKind.SPACE
    }

    /** This device does not reach [documentId] through [via] anymore (it left, was removed, the sharing ended, the document left the folder). */
    suspend fun forget(documentId: String, via: String?) {
        if (via == null) {
            groupMutex.withLock {
                mutex.withLock { joiningInvitations.remove(documentId) }
                val gid = mlsGroupId(documentId)
                if (mls.groupInfo(gid) != null) mls.deleteGroup(gid)
                update(documentId, null) { null }
            }
        } else {
            update(documentId, via) { null }
        }
    }

    /** This device does not share [documentId] anymore, through any access. */
    suspend fun forget(documentId: String) {
        val access = accessOf(documentId) ?: run {
            mutex.withLock { joiningInvitations.remove(documentId) }
            return
        }
        for (state in access.all) forget(documentId, state.space)
    }

    /**
     * Remembers the operations the members of the access through [via] have ([versions], by
     * device): the log is compacted with them.
     */
    suspend fun recordVersions(documentId: String, via: String?, versions: Map<String, Map<String, Long>>) {
        update(documentId, via) { state ->
            val members = state?.members ?: return@update state
            val known = state.versions.toMutableMap()
            var changed = false
            for ((member, vector) in versions) {
                if (members.memberOf(member) == null || member == device) continue
                val merged = merge(known[member].orEmpty(), vector)
                if (merged != known[member]) {
                    known[member] = merged
                    changed = true
                }
            }
            // The devices no longer members are forgotten
            known.keys.retainAll { members.memberOf(it) != null }
            if (changed || known.size != state.versions.size) state.copy(versions = known) else state
        }
    }

    // ==========================================================
    // Connections
    // ==========================================================

    /** What the connection of tag [tag] is about, `null` when it is about nothing this device has. */
    suspend fun match(tag: String): TagMatch? = mutex.withLock {
        for ((documentId, access) in accesses()) {
            for (state in access.all) {
                if (state.closed) continue
                state.keys.mapNotNull { it.documentKey }.firstOrNull { it.tag == tag }?.let { return TagMatch.Member(documentId, it, state.space) }
                if (state.space != null) continue
                for (grant in state.invitations) {
                    val key = DocumentKey.decode(grant.key) ?: continue
                    if (key.tag == tag) return TagMatch.Grant(documentId, key, grant)
                }
            }
            joiningOf(documentId, access)?.takeIf { it.key.tag == tag }?.let { return TagMatch.Joining(documentId, it.key, it) }
        }
        null
    }

    /** The invitation this device joins the own sharing of [documentId] with, while it is not admitted. */
    private fun joiningOf(documentId: String, access: DocumentAccess): Invitation? {
        val own = access.own
        if (own?.members != null) return null
        return joiningInvitations[documentId] ?: own?.joining?.let(Invitation::parse)
    }

    /**
     * What this device can connect with: the keys of every access of the documents (the current one
     * first) and the invitations it joins with; [announced] also the invitations it gives (the
     * owner).
     */
    suspend fun reachable(announced: Boolean): List<TagMatch> = mutex.withLock {
        val accesses = accesses()
        buildList {
            for ((documentId, access) in accesses) {
                for (state in access.all) {
                    if (state.closed) continue
                    state.keys.sortedByDescending { it.epoch }.mapNotNull { it.documentKey }.forEach { add(TagMatch.Member(documentId, it, state.space)) }
                    if (announced && state.space == null) state.invitations.forEach { grant -> DocumentKey.decode(grant.key)?.let { add(TagMatch.Grant(documentId, it, grant)) } }
                }
                joiningOf(documentId, access)?.let { add(TagMatch.Joining(documentId, it.key, it)) }
            }
        }
    }

    private fun newId(): String = Random.nextLong().toULong().toString(16)

    private fun merge(a: Map<String, Long>, b: Map<String, Long>): Map<String, Long> =
        (a.keys + b.keys).associateWith { maxOf(a[it] ?: 0L, b[it] ?: 0L) }

    private companion object {
        const val MAX_COMMIT_HISTORY: Int = 32
    }
}
