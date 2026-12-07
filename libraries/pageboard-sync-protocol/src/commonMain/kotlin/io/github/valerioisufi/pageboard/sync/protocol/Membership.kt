package io.github.valerioisufi.pageboard.sync.protocol

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.json.Json

/** Coarse protocol-independent permissions derived from a member's [Role]. */
public enum class Permission {
    MANAGE_MEMBERS,
    WRITE_OPERATIONS,
    CONFIRM_GIVERS,
    SHARE_INSIDE,
    BRING_SHARED,
    PLACE_IN_SPACES
}

/** What a device may do on a shared document. */
@Serializable
public enum class Role {
    /** Shared the document: admits the others, changes their roles, removes them, ends the sharing. */
    OWNER,
    EDITOR,

    /** Reads the document: its changes are refused by every device. */
    READER;

    /** Explicit permissions conferred by this role within a sharing access. */
    public val permissions: Set<Permission>
        get() = when (this) {
            OWNER -> setOf(
                Permission.MANAGE_MEMBERS,
                Permission.WRITE_OPERATIONS,
                Permission.CONFIRM_GIVERS,
                Permission.SHARE_INSIDE,
                Permission.BRING_SHARED,
                Permission.PLACE_IN_SPACES
            )
            EDITOR -> setOf(Permission.WRITE_OPERATIONS)
            READER -> emptySet()
        }

    /** Whether this role has privilege at least as high as [minimum] without comparing enum ordinals. */
    public fun atLeast(minimum: Role): Boolean = rank(this) >= rank(minimum)

    public companion object {
        private fun rank(role: Role): Int = when (role) {
            READER -> 0
            EDITOR -> 1
            OWNER -> 2
        }

        /** Returns the higher-privilege role between [a] and [b]. */
        public fun higherOf(a: Role, b: Role): Role = if (rank(a) >= rank(b)) a else b
    }
}

/** What a [Membership] is of: a document shared on its own, or a shared folder (a space, see `docs/plans/shared-folders.md`). */
@Serializable
public enum class MembershipKind { DOCUMENT, SPACE }

/**
 * A device working on a shared document: its identity ([DeviceIdentity.publicKey]), any replica
 * it used before derived replicas ([replica], `""` for new members), its name and its [role].
 *
 * [writesUpTo]: the last of its operations under [replica] the devices accept when it may not
 * change the document anymore (made reader, or removed): the ones it made before stay, on every
 * device.
 * [deviceWritesUpTo]: the last of its operations under `Replica.of(device)` accepted when it may
 * not change the document anymore (`null` until restricted after derived replicas).
 */
@Serializable
public data class Member(
    val device: String,
    @OptIn(ExperimentalSerializationApi::class)
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val replica: String = "",
    val name: String,
    val role: Role,
    val writesUpTo: Long? = null,
    @OptIn(ExperimentalSerializationApi::class)
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val deviceWritesUpTo: Long? = null
) {
    /** Whether its operation number [sequence] under its replica of before ([replica]) is accepted. */
    public fun mayWrite(sequence: Long): Boolean = writesUpTo?.let { sequence <= it } ?: (role != Role.READER)

    /** Whether its operation number [sequence] under its derived replica (`Replica.of(device)`) is accepted. */
    public fun mayWriteDerived(sequence: Long): Boolean = deviceWritesUpTo?.let { sequence <= it } ?: (role != Role.READER)
}

/**
 * Who works on a shared document (GRASP Information Expert of what each device may do), written
 * and signed by its owner only ([SignedMembership]): every device keeps the most recent one
 * ([version]) and applies it, so that the owner decides on every device without a server.
 *
 * [epoch]: the key of the document in use (a new one each time a device is removed, so that it
 * cannot follow the document anymore, see `SharingState.keys` of `pageboard-sync`), [keyHash] its
 * hash ([DocumentKey.hash]: the members take that key only; empty in the memberships of before).
 * [ended]: the owner stopped sharing it, every device keeps its copy only.
 *
 * [kind]: of a document ([documentId]) or of a shared folder ([documentId] the identifier of the
 * space): the membership of a space is the one of every document in it.
 */
@Serializable
public data class Membership(
    val documentId: String,
    val owner: String,
    val version: Long = 1,
    val epoch: Int = 1,
    val members: List<Member> = emptyList(),
    val removed: List<Member> = emptyList(),
    val ended: Boolean = false,
    val keyHash: String = "",
    // Not written for a document: its memberships stay as they were, byte for byte
    @OptIn(ExperimentalSerializationApi::class)
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val kind: MembershipKind = MembershipKind.DOCUMENT,
    /**
     * What the owner allows some members beyond their roles ([Grant]; see
     * `docs/plans/shared-access.md`). Not written when empty: a membership of before keeps its bytes.
     */
    @OptIn(ExperimentalSerializationApi::class)
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val grants: List<Grant> = emptyList(),
    /**
     * The shared folders the item of this sharing is in, as its owner names them ([SpaceRef]): the
     * members take the membership of each from its owner only. Not written when empty.
     */
    @OptIn(ExperimentalSerializationApi::class)
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val spaces: List<SpaceRef> = emptyList()
) {
    @Transient
    private val derivedMembers: Map<String, Member> = buildMap {
        for (member in members) {
            val key = Replica.of(member.device)
            if (key !in this) put(key, member)
        }
    }

    @Transient
    private val derivedRemoved: Map<String, Member> = removed.associateBy { Replica.of(it.device) }

    @Transient
    private val formerMembers: Map<String, Member> = buildMap {
        for (member in members) {
            if (member.replica.isNotEmpty() && !Replica.isDerived(member.replica) && member.replica !in this) {
                put(member.replica, member)
            }
        }
    }

    @Transient
    private val formerRemoved: Map<String, Member> = buildMap {
        for (member in removed) {
            if (member.replica.isNotEmpty() && !Replica.isDerived(member.replica)) {
                put(member.replica, member)
            }
        }
    }

    public fun memberOf(device: String): Member? = members.firstOrNull { it.device == device }

    /** The device making the operations of [replica]: a member's, or a removed one's (see [OperationProof]). */
    public fun deviceOf(replica: String): String? = if (Replica.isDerived(replica)) {
        (derivedMembers[replica] ?: derivedRemoved[replica])?.device
    } else {
        (formerMembers[replica] ?: formerRemoved[replica])?.device
    }

    /** Whether the operation [sequence] of [replica] is accepted (the replicas never members: refused). */
    public fun mayWrite(replica: String, sequence: Long): Boolean = if (Replica.isDerived(replica)) {
        derivedMembers[replica]?.let { return it.mayWriteDerived(sequence) }
        derivedRemoved[replica]?.let { sequence <= (it.deviceWritesUpTo ?: 0L) } ?: false
    } else {
        formerMembers[replica]?.let { return it.mayWrite(sequence) }
        formerRemoved[replica]?.let { sequence <= (it.writesUpTo ?: 0L) } ?: false
    }

    /**
     * Whether the operation [sequence] of [replica] may use [capability]: the owner holds every
     * one; a member holds it by a grant covering it now, or held it up to that operation
     * ([Grant.upTo]).
     */
    public fun holds(capability: String, replica: String, sequence: Long): Boolean {
        val member = if (Replica.isDerived(replica)) derivedMembers[replica] else formerMembers[replica]
        if (member != null && member.device == owner) return true
        return grants.any { grant ->
            grant.capability == capability && (member != null && grant.covers(member) || grant.upTo[replica]?.let { sequence <= it } == true)
        }
    }

    /** The grants of [capability]. */
    public fun grantsOf(capability: String): List<Grant> = grants.filter { it.capability == capability }

    /** Whether [replica] is (or was) a member: its operations can be decided on. */
    public fun knows(replica: String): Boolean = if (Replica.isDerived(replica)) {
        replica in derivedMembers || replica in derivedRemoved
    } else {
        replica in formerMembers || replica in formerRemoved
    }

    public fun encode(): ByteArray = json.encodeToString(serializer(), this).encodeToByteArray()

    /** This membership signed by the owner [identity]. */
    public fun signedBy(identity: DeviceIdentity): SignedMembership {
        require(identity.publicKey == owner) { "Only the owner signs the membership" }
        val bytes = encode()
        return SignedMembership(bytes, identity.sign(bytes))
    }

    internal companion object {
        val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    }
}

/** A [Membership] as its owner signed it ([bytes], [signature]): it travels as such. */
@Serializable
public class SignedMembership(public val bytes: ByteArray, internal val signature: ByteArray) {
    /** The membership, if signed by [owner] (the owner known for the document), otherwise `null`. */
    public fun open(owner: String): Membership? {
        if (!DeviceIdentity.verify(owner, bytes, signature)) return null
        return try {
            Membership.json.decodeFromString(Membership.serializer(), bytes.decodeToString()).takeIf { it.owner == owner }
        } catch (_: Exception) {
            null
        }
    }
}
