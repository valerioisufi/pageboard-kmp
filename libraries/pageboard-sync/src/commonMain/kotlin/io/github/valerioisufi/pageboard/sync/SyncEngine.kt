package io.github.valerioisufi.pageboard.sync

import dev.whyoleg.cryptography.random.CryptographyRandom
import io.github.valerioisufi.pageboard.model.AttachmentChange
import io.github.valerioisufi.pageboard.model.AttachmentReceiver
import io.github.valerioisufi.pageboard.model.DocumentAttachments
import io.github.valerioisufi.pageboard.model.DocumentResource
import io.github.valerioisufi.pageboard.model.Stamp
import io.github.valerioisufi.pageboard.model.change.ChangeObserver
import io.github.valerioisufi.pageboard.model.change.ChangeOrigin
import io.github.valerioisufi.pageboard.model.change.DocumentSession
import io.github.valerioisufi.pageboard.model.change.DocumentSnapshot
import io.github.valerioisufi.pageboard.model.change.HybridClock
import io.github.valerioisufi.pageboard.model.change.Operation
import io.github.valerioisufi.pageboard.model.change.OperationId
import io.github.valerioisufi.pageboard.model.change.TextData
import io.github.valerioisufi.pageboard.model.change.snapshot
import io.github.valerioisufi.pageboard.platform.PlatformFiles
import io.github.valerioisufi.pageboard.platform.Sha256
import io.github.valerioisufi.pageboard.platform.currentTimeMillis
import io.github.valerioisufi.pageboard.store.OpenDocument
import io.github.valerioisufi.pageboard.store.OpenDocuments
import io.github.valerioisufi.pageboard.store.space.CatalogItemKind
import io.github.valerioisufi.pageboard.store.space.CatalogOperation
import io.github.valerioisufi.pageboard.store.space.SharedAs
import io.github.valerioisufi.pageboard.store.space.SpaceLibrary
import io.github.valerioisufi.pageboard.sync.protocol.DeviceAddress
import io.github.valerioisufi.pageboard.sync.protocol.DeviceIdentity
import io.github.valerioisufi.pageboard.sync.protocol.DocumentKey
import io.github.valerioisufi.pageboard.sync.protocol.InMemoryMlsGroupService
import io.github.valerioisufi.pageboard.sync.protocol.Invitation
import io.github.valerioisufi.pageboard.sync.protocol.InvitationKind
import io.github.valerioisufi.pageboard.sync.protocol.MAX_FRAME_SIZE
import io.github.valerioisufi.pageboard.sync.protocol.MailboxKey
import io.github.valerioisufi.pageboard.sync.protocol.Member
import io.github.valerioisufi.pageboard.sync.protocol.Membership
import io.github.valerioisufi.pageboard.sync.protocol.MlsGroupService
import io.github.valerioisufi.pageboard.sync.protocol.OperationProof
import io.github.valerioisufi.pageboard.sync.protocol.OperationSeal
import io.github.valerioisufi.pageboard.sync.protocol.PROTOCOL_VERSION
import io.github.valerioisufi.pageboard.sync.protocol.Permission
import io.github.valerioisufi.pageboard.sync.protocol.WireHello
import io.github.valerioisufi.pageboard.sync.protocol.MembershipKind
import io.github.valerioisufi.pageboard.sync.protocol.SpaceRef
import io.github.valerioisufi.pageboard.sync.protocol.Placement
import io.github.valerioisufi.pageboard.sync.protocol.Replica
import io.github.valerioisufi.pageboard.sync.protocol.Capability
import io.github.valerioisufi.pageboard.sync.protocol.Grant
import io.github.valerioisufi.pageboard.sync.protocol.Role
import io.github.valerioisufi.pageboard.sync.protocol.Route
import io.github.valerioisufi.pageboard.sync.protocol.SealedOperation
import io.github.valerioisufi.pageboard.sync.protocol.SignedMembership
import io.github.valerioisufi.pageboard.sync.protocol.SyncChannel
import io.github.valerioisufi.pageboard.sync.protocol.SyncException
import io.github.valerioisufi.pageboard.sync.protocol.SyncTransport
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.min
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ClosedSendChannelException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import io.github.valerioisufi.pageboard.sync.protocol.ExperimentalSyncApi

/** A device working on the document [documentId] with this one ([device]: its identity, see [DeviceIdentity]). */
public data class Peer(val documentId: String, val replica: String, val name: String, val device: String = "")

/**
 * A device asking to join the document [documentId] with an invitation needing the approval of
 * the owner (see [SyncEngine.answer]), as long as it stays connected.
 */
public class JoinRequest internal constructor(public val documentId: String, public val device: String, public val name: String, public val role: Role) {
    internal val decision = CompletableDeferred<Boolean>()
}

/**
 * Where the root of a shared folder joined goes in the library (see `docs/plans/shared-folders.md`): a
 * new folder at the root named as the folder shared ([NewFolder]), a folder of the library
 * ([Folder]), or the library itself, whose documents and folders then go into the shared folder
 * too ([Library]).
 */
public sealed interface SpaceRoot {
    public data object NewFolder : SpaceRoot

    public data object Library : SpaceRoot

    public data class Folder(val folderId: String) : SpaceRoot

    /**
     * Where the folder already is, a shared folder inside another one this device is in (see
     * `docs/plans/shared-access.md`): the folder the other one names as its root; a new folder when
     * none does.
     */
    public data object InPlace : SpaceRoot
}

/** Where this device is in joining a document with an invitation. */
public enum class JoinStatus { LOOKING_FOR_OWNER, WAITING_APPROVAL, ADMITTED, REFUSED }

/**
 * Keeps the shared documents of this device the same as on the other devices (GRASP Controller
 * of working on a document with others): over every connection ([accept], [connect]) the two
 * devices prove who they are ([identity]), check that the other one is a member of the document
 * ([DocumentSharing]), then send each other the operations the other misses, then the operations
 * as they are made (the ones of the other devices too: a device relays them), and the files of
 * the resources. The operations of a device that may not change the document ([Role.READER], a
 * device removed) are refused by every device.
 *
 * The owner of a document admits the devices joining with its invitations ([invite]), at once or
 * once approved ([joinRequests]), gives them their roles, removes them (the document gets a new
 * key: a device removed cannot follow it anymore) and ends the sharing; every device follows the
 * membership the owner signs.
 *
 * The data the extensions of the editor keep beside the documents ([attachments], e.g. the
 * lectures) travel too, in items whose versions the devices compare; a transfer interrupted goes
 * on from where it stopped. The operations every member has are removed from the log
 * (see [OpenDocument.compact]).
 *
 * The documents are changed through their [OpenDocuments] session, open in an editor or not;
 * the connections come from any [SyncTransport] (encrypted and authenticated by QUIC/TLS 1.3 and MLS).
 * The documents received from the other devices are stored in the folder [receivedFolder] gives.
 *
 * [scope] runs the connections (a supervisor scope: a connection failing does not stop the
 * others). A connection with nothing to send says it is still there every [keepAliveMs]; one the
 * other device has said nothing on for three times as long is lost (a device gone without closing
 * it: out of the network, asleep...) and closed, so that it can be made again. `0`: never.
 *
 * The members of the documents give each other where they can be reached ([addresses], see
 * [publishAddress]), kept in [addressBook]: the controllers of the transports connect to them.
 *
 * With [spaces], whole folders and the library are shared too (see `docs/plans/shared-folders.md`): a
 * connection about a shared folder carries the changes of its catalog (signed, as the operations),
 * and its documents are synchronized as the documents shared on their own, with the keys and the
 * membership of the folder.
 */
@ExperimentalSyncApi
public class SyncEngine(
    private val documents: OpenDocuments,
    shared: SharedDocuments,
    private val scope: CoroutineScope,
    private val deviceName: () -> String,
    private val files: ResourceFiles = PlatformResourceFiles,
    private val keepAliveMs: Long = 4_000,
    private val attachments: DocumentAttachments? = null,
    identity: DeviceIdentity = DeviceIdentity.generate(),
    private val receivedFolder: suspend () -> String? = { null },
    private val addressBook: AddressBook = InMemoryAddressBook(),
    private val spaces: SpaceLibrary? = null,
    mailboxCursors: MailboxCursors = InMemoryMailboxCursors(),
    mls: MlsGroupService = InMemoryMlsGroupService(identity),
    private val diagnostics: SyncDiagnostics = SyncDiagnostics.NONE
) {
    private val sharing = DocumentSharing(shared, identity, mls = mls)

    /** The sharing of the shared folders and of their documents (see `docs/plans/shared-folders.md`), when the application keeps spaces. */
    private val spaceSharing = spaces?.let { SpaceSharing(it, identity, sharing, mls = mls) }

    /**
     * What this device takes from the others, whatever brings it: the checks of the operations, of
     * the changes of the catalogs, of who gives a document (see `docs/plans/store-and-forward-relay.md`).
     */
    private val intake = Intake(
        sharing, spaces, spaceSharing, documents.strokeModeller,
        ownReplicas = { ownReplicas() },
        isAhead = { isAhead(it) },
        refuse = { itemId, reason, ids -> refuse(itemId, reason, ids) },
        forgetClockRefusals = { itemId, replicas -> forgetClockRefusals(itemId, replicas) }
    )

    /** The visits to a store of the changes kept for the devices offline (see [visit]). */
    private val mailboxes = MailboxSync(object : MailboxSync.Host {
        override val identity: DeviceIdentity get() = this@SyncEngine.identity
        override val sharing: DocumentSharing get() = this@SyncEngine.sharing
        override val spaceSharing: SpaceSharing? get() = this@SyncEngine.spaceSharing
        override val spaces: SpaceLibrary? get() = this@SyncEngine.spaces
        override val intake: Intake get() = this@SyncEngine.intake
        override val documents: OpenDocuments get() = this@SyncEngine.documents

        override suspend fun replica(): String = this@SyncEngine.replica()

        override suspend fun formerReplicas(): Set<String> = documents.store.formerReplicaIds()

        override suspend fun receiving(documentId: String): MailboxSync.ReceivingDocument? {
            val sync = acquire(documentId) ?: return null
            return MailboxSync.ReceivingDocument(
                sync.open,
                remember = { sync.remember(it) },
                apply = { operations ->
                    // Given to every connection of the document, as the ones made here
                    sync.open.edit { session -> operations.toMutableList().also { applyPending(session, it) } }.also {
                        if (it.size < operations.size) requestResourcesOfLinks(sync)
                    }
                },
                release = { release(sync) }
            )
        }

        override suspend fun membershipAdopted(sharingId: String, space: Boolean) {
            val access = if (space) spaceSharing?.spaces ?: return else sharing
            access.stateOf(sharingId, null)?.let { onMembershipChanged(sharingId, it, from = null, access = access) }
        }

        override suspend fun catalogTaken(spaceId: String, operations: List<CatalogOperation>) {
            followSpace(spaceId)
            catalogChanged.tryEmit(Unit)
            for (link in linksOf(spaceId).filter { it.space && it.authorized }) {
                link.catalogLock.withLock { if (link.catalogCaughtUp) sendCatalog(link, operations) }
            }
        }

        override suspend fun accessMembershipLearned(documentId: String, message: AccessMembership) {
            linksOf(documentId).filter { it.authorized && !it.space }.forEach { it.send(message) }
        }

        override suspend fun connectedDevices(sharingId: String, space: Boolean): Set<String> =
            connections.connectedDevices(sharingId, space)

        override suspend fun isAnchored(documentId: String, via: String?, membership: Membership, owner: String, placement: Placement?): Boolean =
            this@SyncEngine.isAnchored(documentId, via, membership, owner, placement)

        override suspend fun adopt(snapshot: DocumentSnapshot, base: Map<String, Long>): Boolean {
            if (documents.store.loadDocument(snapshot.id) != null) return false
            val sync = this@SyncEngine.adopt(snapshot, base)
            try {
                // Kept with the document now that it is here; the owners of its folders confirm who gives it
                sharing.saveAgain(snapshot.id)
                sharing.accessOf(snapshot.id)?.spaces?.forEach { state -> state.space?.let { spaceSharing?.confirmGivers(it) } }
            } finally {
                release(sync)
            }
            return true
        }

        override suspend fun compact(documentId: String) {
            val sync = acquire(documentId) ?: return
            try {
                compact(documentId, sync)
            } finally {
                release(sync)
            }
        }
    }, mailboxCursors)

    /**
     * Visits [store], a store of the changes kept for the devices offline (see
     * `docs/plans/store-and-forward-relay.md`): what was left in the mailboxes of the accesses of
     * this device since its last visit is taken as from a connection of each access (what waits is
     * read again at the next visit), then what the members not connected may lack is left there.
     * One visit at a time; a record that does not check is dropped and counted.
     *
     * @throws SyncException when the store cannot be reached or does not keep to its protocol:
     *   what was taken so far stays taken.
     */
    public suspend fun visit(store: MailboxStore): MailboxVisit = mailboxes.visit(store)

    /**
     * What the visits to the store found of the document or the shared folder [itemId] (see
     * [MailboxStatus]); `null` before any visit concerning it.
     */
    public suspend fun mailboxOf(itemId: String): MailboxStatus? = mailboxes.statusOf(itemId)

    /**
     * Returns the opaque 64-character hex identifiers of all active mailboxes this device currently
     * reads or writes, suitable for registering silent push notifications without exposing keys.
     */
    public suspend fun activeMailboxIds(): Set<String> = mailboxes.activeMailboxIds()

    /** Whether the visits relay the operations of the authors not in an access into it (for the tests). */
    internal var mailboxRelays: Boolean
        get() = mailboxes.relays
        set(value) {
            mailboxes.relays = value
        }

    /** Where the root of each space being joined goes, as the user chose (see [joinSpace]). */
    private val spaceRoots = mutableMapOf<String, SpaceRoot>()

    /** One shared folder kept in the library at a time: admitted over two connections, it is kept once. */
    private val spaceJoins = Mutex()

    /**
     * The changes of other devices refused here (see [refusedOf]), by item, then by replica and
     * reason: their sequences, at most [MAX_REFUSED]. Items and replicas are the ones of this
     * device's memberships, so what another device sends cannot make it grow without bound.
     */
    private val refusals = mutableMapOf<String, MutableMap<Pair<String, RefusedChanges.Reason>, MutableSet<Long>>>()
    private val refusalsLock = Mutex()

    /** The heads of the documents of each space, as each member connected said them (under [mutex]): space, device, heads. */
    private val remoteHeads = mutableMapOf<String, MutableMap<String, Map<String, String>>>()

    /** What a shared folder holds changed (here or received): its heads to tell again (see [tellHeads]). */
    private val catalogChanged = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    /** The heads of the documents of each space as this device last said them (under [mutex]). */
    private val ownHeads = mutableMapOf<String, Map<String, String>>()

    /** The documents this device works on lately (its presence, see [updatePresence]), with a number changed at each presence. */
    private val workedOn = mutableMapOf<String, Long>()
    private var presenceCount = 0L

    /**
     * The documents of the shared folders to connect about now (see [reachable]): the ones whose
     * heads differ from a member's, missing on either side, or worked on here; the others of a space
     * have no connection of their own (see `docs/plans/shared-folders.md`, phase 4b).
     */
    private val wantedDocuments = MutableStateFlow<Set<String>>(emptySet())
    private val identity get() = sharing.identity

    /** The versions of the items beside the documents, signed (see [ItemVersion]). */
    private val itemSignatures = ItemSignatures({ identity }, CHUNK_SIZE)

    /** The hash of what came of the items whose transfer was interrupted, by document, key and version (see [keepPartialHash]). */
    private val partialHashes = LinkedHashMap<Triple<String, String, String>, Triple<Long, Sha256, String>>()
    private val partialLock = Mutex()
    private val mutex = Mutex()
    private val syncs = mutableMapOf<String, DocumentSync>()
    private val connections = ConnectionManager<Link>()
    private val presenceRelay = PresenceRelay(WHOLE_PRESENCE_MS)
    private val resourceUploads = Semaphore(MAX_RESOURCE_UPLOADS)
    private val connected = MutableStateFlow<List<Peer>>(emptyList())

    /** The devices connected (members of the document of the connection), with the document each one works on. */
    public val peers: StateFlow<List<Peer>> = connected.asStateFlow()

    /** This device among the members of the documents ([DeviceIdentity.publicKey]). */
    public val device: String get() = identity.publicKey

    /** The memberships of the shared documents (who works on each one, as the owner decided). */
    public val memberships: StateFlow<Map<String, Membership>> get() = sharing.memberships

    /** The memberships of the shared folders (who works on each one and on its documents, as the owner decided). */
    public val spaceMemberships: StateFlow<Map<String, Membership>> = spaceSharing?.spaces?.memberships ?: MutableStateFlow(emptyMap())

    private val changedFlow = MutableSharedFlow<String>(extraBufferCapacity = 64)

    /** Documents and shared folders whose keys or invitations changed: what to announce on the network (see [reachable]). */
    public val sharingChanged: SharedFlow<String> = changedFlow

    private val requests = MutableStateFlow<List<JoinRequest>>(emptyList())

    /** The devices waiting for the approval of this device, the owner, to join a document. */
    public val joinRequests: StateFlow<List<JoinRequest>> = requests.asStateFlow()

    private val joinStates = MutableStateFlow<Map<String, JoinStatus>>(emptyMap())

    /** The documents this device is joining with an invitation, and where it is. */
    public val joining: StateFlow<Map<String, JoinStatus>> = joinStates.asStateFlow()

    private val otherVersion = MutableStateFlow(false)

    /**
     * Whether a device with another version of the application tried to work with this one: what
     * it sends cannot be read, so its connections are closed (the devices need the same version).
     */
    public val otherVersionMet: StateFlow<Boolean> = otherVersion.asStateFlow()

    /**
     * The incoming channels of devices not known yet (before their first frame decrypted), a few
     * at a time: each one may hold a thread of its transport and the frames it sends.
     */
    private val strangers = Semaphore(MAX_STRANGERS)

    /** The files of the resources being received (they go on over another connection). */
    private val downloads = ResourceDownloads(files, MAX_RESOURCE_SIZE)

    private val known = KnownAddresses()
    private val own = MutableStateFlow<Map<String, DeviceAddress>>(emptyMap())
    private val addressesLoaded = CompletableDeferred<Unit>()
    private val addressesMutex = Mutex()

    /**
     * Where the other members of the shared documents can be reached, by device ([Member.device])
     * and transport: what they said, signed (see [DeviceAddress]), kept from one start to the next.
     */
    public val addresses: StateFlow<Map<String, Map<String, DeviceAddress>>> get() = known.all

    /** Where this device can be reached, by transport (see [publishAddress]). */
    public val ownAddresses: StateFlow<Map<String, DeviceAddress>> = own.asStateFlow()

    init {
        scope.launch { loadAddresses() }
        scope.launch { sharing.changed.collect { changedFlow.emit(it) } }
        spaceSharing?.let { spaceSharing ->
            scope.launch { spaceSharing.spaces.changed.collect { changedFlow.emit(it) } }
            // The changes of the folders made here: to the members connected
            scope.launch { spaces?.localOperations?.collect { onLocalCatalogOperation(it.spaceId, it.operation) } }
            scope.launch { followSpaces() }
            // The documents changed (here or received), or what a folder holds (a document moved in
            // keeps its time of change): their heads told again, once they settle
            scope.launch {
                val changes = merge(
                    documents.store.documents.map { list -> list.map { it.id to it.modifiedAt } }.distinctUntilChanged().map { },
                    attachments?.changes?.map { } ?: emptyFlow(),
                    catalogChanged
                )
                @OptIn(FlowPreview::class)
                changes.debounce(HEADS_SETTLE_MS).collect { tellHeads() }
            }
        }
        attachments?.let { attachments ->
            // The items beside the documents changed here: to the devices on their document
            scope.launch { attachments.changes.collect(::onAttachmentChanged) }
            scope.launch { attachments.wantedAgain.collect { documentId -> linksOf(documentId).forEach { askForOffered(it) } } }
        }
    }

    /**
     * Where the other devices are on the documents (see [Presence]); a device that stops sending
     * its presence for a while is gone (see [Presence.receivedAt]).
     */
    public val presences: StateFlow<List<Presence>> = presenceRelay.presences

    /** The replica of this device (verified bound to [identity]). */
    private var ownReplica: String? = null

    private suspend fun replica(): String = ownReplica ?: documents.replicaId().also { actual ->
        check(actual == Replica.of(device)) {
            "The store's replica ($actual) is not bound to this device identity; bind it at start with StoreIdentity.of(store)"
        }
        ownReplica = actual
    }

    private suspend fun ownReplicas(): Set<String> = setOf(replica()) + documents.store.formerReplicaIds()

    /** The pre-update UUID replica of this store (if any), for naming when sharing a document or folder. */
    private suspend fun ownFormerReplica(documentId: String? = null): String {
        val candidates = documents.store.formerReplicaIds().filter { !Replica.isDerived(it) }
        if (candidates.isEmpty()) return ""
        if (candidates.size == 1 || documentId == null) return candidates.first()
        val vector = spaces?.takeIf { it.has(documentId) }?.versionVector(documentId)
            ?: documents.store.versionVector(documentId)
        return candidates.firstOrNull { it in vector } ?: candidates.first()
    }

    public suspend fun updatePresence(presence: Presence) {
        markWorkedOn(presence.documentId)
        val replica = replica()
        val message = presenceRelay.prepareOutgoing(presence.documentId, replica, deviceName(), presence)
        val targets = connections.filter { it.documentId == presence.documentId && it.authorized }
        if (targets.isEmpty()) return
        // Signed by this device, so that the devices it reaches through others know who made it
        val content = SyncCodec.encodePresence(message)
        val signed = PresenceMessage(content, device, identity.sign(presenceProof(presence.documentId, content)))
        targets.forEach { it.trySend(signed) }
    }

    // ==========================================================
    // Sharing
    // ==========================================================

    /**
     * Shares the document [documentId] (titled [title]), this device becoming its owner (unless it
     * is shared already): an invitation for the devices joining as [role], approved first by this
     * device when [approval], reaching this one at [addresses] (by transport: where it is now, by
     * default, see [publishAddress]).
     *
     * @return `null` when this device is not the owner of the document (only the owner invites).
     */
    public suspend fun invite(
        documentId: String,
        title: String,
        role: Role = Role.EDITOR,
        approval: Boolean = false,
        addresses: Map<String, String> = ownAddressesByTransport()
    ): Invitation? {
        replica()
        val access = sharingOf(documentId)
        val state = access.stateOf(documentId, null)
        if (state?.members == null && access === sharing) {
            // A document of a shared folder: shared on its own only as the folder allows (its owner, or a member it granted)
            val inSpaces = sharing.accessOf(documentId)?.spaces?.mapNotNull { it.space }.orEmpty()
            if (inSpaces.any { space -> spaceSharing?.mayShareItem(space) != true }) return null
            sharing.share(documentId, ownFormerReplica(documentId), deviceName())
            nameSpaces(documentId)
        } else if (state?.members == null) {
            sharing.share(documentId, ownFormerReplica(documentId), deviceName())
        }
        val grant = access.invite(documentId, role, approval) ?: return null
        return Invitation(documentId, title, DocumentKey.decode(grant.key)!!, DeviceIdentity.fingerprint(device), addresses, kindOf(documentId))
    }

    /** The invitations of the document [documentId] (this device is its owner). */
    public suspend fun invitationsOf(documentId: String): List<InvitationGrant> = sharingOf(documentId).stateOf(documentId, null)?.invitations.orEmpty()

    /** What an invitation to [id] is to: a document, a folder or the library (see `docs/plans/shared-folders.md`). */
    private suspend fun kindOf(id: String): InvitationKind {
        val space = spaces?.spaces()?.firstOrNull { it.id == id } ?: return InvitationKind.DOCUMENT
        return if (space.rootFolderId == null) InvitationKind.LIBRARY else InvitationKind.FOLDER
    }

    /** The invitation [grant] as a link to give, reaching this device at [addresses] (by transport). */
    public fun invitationOf(
        documentId: String,
        title: String,
        grant: InvitationGrant,
        addresses: Map<String, String> = ownAddressesByTransport(),
        kind: InvitationKind = InvitationKind.DOCUMENT
    ): Invitation = Invitation(documentId, title, DocumentKey.decode(grant.key)!!, DeviceIdentity.fingerprint(device), addresses, kind)

    private fun ownAddressesByTransport(): Map<String, String> = own.value.mapValues { it.value.address }

    /** Revokes the invitation [grantId] of [documentId]: nobody joins with it anymore (the devices joined stay). */
    public suspend fun revokeInvitation(documentId: String, grantId: String) {
        sharingOf(documentId).revoke(documentId, grantId)
        linksOf(documentId).filter { (it.match as? TagMatch.Grant)?.grant?.id == grantId && !it.authorized }.forEach { it.channel.close() }
    }

    /** Approves (or refuses) the device of [request] joining its document. */
    public fun answer(request: JoinRequest, approve: Boolean) {
        requests.update { it - request }
        request.decision.complete(approve)
    }

    /** Gives the member [target] of [documentId] the role [role] (this device is the owner). */
    public suspend fun setRole(documentId: String, target: String, role: Role) {
        val access = sharingOf(documentId)
        val member = access.membershipOf(documentId, null)?.memberOf(target) ?: return
        val derived = lastSequenceOf(documentId, Replica.of(target))
        val former = if (member.replica.isNotEmpty() && !Replica.isDerived(member.replica)) lastSequenceOf(documentId, member.replica) else 0L
        val state = access.setRole(documentId, target, role, derived, former) ?: return
        onMembershipChanged(documentId, state, from = null, access = access)
    }

    /**
     * Who has the document or the shared folder [itemId], and through what (see [ItemAccess]): its
     * own sharing, the shared folders around it (innermost first), the memberships learned of the
     * ones this device is not in too; `null` when it is shared none of these ways.
     */
    public suspend fun accessOf(itemId: String): ItemAccess? {
        val library = spaces
        val spaces = spaceSharing?.spaces
        val sources = mutableListOf<AccessSource>()
        if (spaces?.stateOf(itemId) != null) {
            spaces.membershipOf(itemId)?.let { sources += AccessSource.Own(it) }
            val root = library?.spaces()?.firstOrNull { it.id == itemId }?.rootFolderId
            if (root != null) {
                for (outer in library.spacesOf(root)) spaces.membershipOf(outer.id)?.let { sources += AccessSource.Space(outer.id, it) }
            }
        } else {
            val access = sharing.accessOf(itemId) ?: return null
            (sharing.membershipOf(itemId, null) ?: sharing.learnedOf(itemId, null))?.let { sources += AccessSource.Own(it) }
            val around = library?.spacesOf(itemId)?.map { it.id }.orEmpty()
            val reached = (access.spaces + access.learned).mapNotNull { it.space }.distinct()
            for (space in reached.sortedBy { around.indexOf(it).takeIf { index -> index >= 0 } ?: Int.MAX_VALUE }) {
                val membership = spaces?.membershipOf(space) ?: sharing.learnedOf(itemId, space) ?: continue
                sources += AccessSource.Space(space, membership)
            }
        }
        return if (sources.isEmpty()) null else ItemAccess(itemId, sources, device)
    }

    /**
     * The changes of other devices to the document or the shared folder [itemId] that wait here,
     * by replica, and why (see [WaitingChanges]): empty when none does. What waits is on the
     * connections open now; a connection closed takes its changes with it, and they come again.
     */
    public suspend fun waitingOf(itemId: String): List<WaitingChanges> {
        val held = connections.filter { it.documentId == itemId && !it.closed }.map { it.space to it.waitingCount }
        // The same change may wait on two connections: counted once, where the most wait
        val counts = HashMap<Pair<Boolean, String>, Int>()
        for ((space, waiting) in held) for ((replica, count) in waiting) counts[space to replica] = maxOf(counts[space to replica] ?: 0, count)
        if (counts.isEmpty()) return emptyList()
        val union = sharing.unionOf(itemId)
        val folder = spaceSharing?.spaces?.membershipOf(itemId)
        return counts.map { (key, count) ->
            val (space, replica) = key
            when {
                space -> {
                    val known = folder?.knows(replica) == true
                    WaitingChanges(itemId, replica, folder?.deviceOf(replica), count, if (known) WaitingChanges.Reason.EARLIER_MISSING else WaitingChanges.Reason.UNKNOWN_DEVICE)
                }
                union?.disagreesOn(replica) == true -> WaitingChanges(itemId, replica, null, count, WaitingChanges.Reason.DEVICES_DISAGREE)
                else -> WaitingChanges(itemId, replica, union?.deviceOf(replica), count, WaitingChanges.Reason.UNKNOWN_DEVICE)
            }
        }.sortedWith(compareBy<WaitingChanges> { it.reason }.thenBy { it.replica })
    }

    /**
     * The changes of other devices to the document or the shared folder [itemId] refused here since
     * the engine started, by replica, and why (see [RefusedChanges]): empty when none was. Kept in
     * memory only, at most [MAX_REFUSED] changes counted for each replica and reason.
     */
    public suspend fun refusedOf(itemId: String): List<RefusedChanges> {
        val held = refusalsLock.withLock { refusals[itemId]?.mapValues { it.value.size }.orEmpty() }
        if (held.isEmpty()) return emptyList()
        val union = sharing.unionOf(itemId)
        val folder = spaceSharing?.spaces?.membershipOf(itemId)
        return held.map { (key, count) ->
            val (replica, reason) = key
            val device = when (reason) {
                RefusedChanges.Reason.NOT_ADMITTED -> folder?.deviceOf(replica)
                RefusedChanges.Reason.CLOCK_AHEAD, RefusedChanges.Reason.CLOCK_AHEAD_THERE -> union?.deviceOf(replica) ?: folder?.deviceOf(replica)
                RefusedChanges.Reason.NOT_ALLOWED -> union?.deviceOf(replica)
            }
            RefusedChanges(itemId, replica, device, count, reason)
        }.sortedWith(compareBy<RefusedChanges> { it.reason }.thenBy { it.replica })
    }

    /**
     * Whether [stamp] is further ahead of the clock here than a stamp made elsewhere may be
     * ([HybridClock.MAX_AHEAD_MS]): the clock of this device or of the one that made it is off.
     */
    private fun isAhead(stamp: Stamp): Boolean = stamp.time > currentTimeMillis() + HybridClock.MAX_AHEAD_MS

    /** A change of each of [replicas] was taken for [itemId]: their clocks agree with this one again. */
    private suspend fun forgetClockRefusals(itemId: String, replicas: Set<String>) = refusalsLock.withLock {
        val byReplica = refusals[itemId] ?: return@withLock
        val clock = setOf(RefusedChanges.Reason.CLOCK_AHEAD, RefusedChanges.Reason.CLOCK_AHEAD_THERE)
        if (byReplica.keys.removeAll { (replica, reason) -> reason in clock && replica in replicas } && byReplica.isEmpty()) {
            refusals.remove(itemId)
        }
    }

    /**
     * The device at the other end of [link] closes it for [reason]: what it refused of this device
     * is kept to be told (see [RefusedChanges.Reason.CLOCK_AHEAD_THERE]).
     */
    private suspend fun onClosing(link: Link, reason: ClosingReason) {
        val peer = link.peer ?: return
        when (reason) {
            ClosingReason.CLOCK_AHEAD -> refuse(link.documentId, RefusedChanges.Reason.CLOCK_AHEAD_THERE, listOf(OperationId(peer.replica, 0)))
        }
    }

    /** Keeps that the changes [ids] of [itemId] were refused, for [reason] (see [refusedOf]). */
    private suspend fun refuse(itemId: String, reason: RefusedChanges.Reason, ids: List<OperationId>) = refusalsLock.withLock {
        val byReplica = refusals.getOrPut(itemId) { mutableMapOf() }
        for (id in ids) {
            val sequences = byReplica.getOrPut(id.replica to reason) { mutableSetOf() }
            if (sequences.size < MAX_REFUSED) sequences += id.sequence
        }
    }

    /**
     * Whether the document [documentId], shared on its own, stays out of the shared folder
     * [spaceId] when it would be brought in (see `SpaceLibrary` and `docs/plans/shared-access.md`):
     * the folder does not let this device bring it in (its owner, or a member it granted
     * [Capability.BRING_SHARED] or [Capability.SHARE_INSIDE]), or its own sharing is another
     * device's and does not name the folder (its owner's consent). A document not shared on its own
     * is not kept out.
     */
    public suspend fun keepsApart(spaceId: String, documentId: String): Boolean {
        val own = sharing.stateOf(documentId, null) ?: return false
        if (own.members == null) return false
        val spaceSharing = spaceSharing ?: return true
        if (!spaceSharing.mayShareItem(spaceId)) return true
        if (own.owner == device) return false
        val membership = sharing.membershipOf(documentId, null) ?: return true
        return membership.spaces.none { it.space == spaceId && it.writesUpTo == null } && own.placement?.ref?.space != spaceId
    }

    /**
     * Puts the document [documentId] into the shared folder [spaceId] of [spaceOwner], as far as its
     * own sharing goes (see `docs/plans/shared-access.md`): its owner names the folder
     * ([SpaceRef]); a member it granted [Capability.PLACE_IN_SPACES] signs a [Placement]. The
     * folder takes it in when its library brings it there.
     *
     * @return whether the own sharing of the document names the folder now.
     */
    public suspend fun place(documentId: String, spaceId: String, spaceOwner: String): Boolean {
        val own = sharing.stateOf(documentId, null) ?: return false
        val membership = own.members ?: return false
        val ref = SpaceRef(spaceId, spaceOwner)
        if (own.owner == device) {
            sharing.nameSpace(documentId, ref)?.let { onMembershipChanged(documentId, it, from = null) }
        } else {
            membership.memberOf(device) ?: return false
            if (!membership.holds(Capability.PLACE_IN_SPACES, Replica.of(device), Long.MAX_VALUE)) return false
            sharing.keepPlacement(documentId, Placement.sign(identity, documentId, ref))
        }
        spaces?.reconcile()
        return true
    }

    /**
     * Gives [grants] to the members of [id], a document or a shared folder (this device is its owner,
     * see [Grant] and `docs/plans/shared-access.md`): what a member loses it keeps up to its last
     * operation this device has.
     */
    public suspend fun setGrants(id: String, grants: List<Grant>) {
        val access = sharingOf(id)
        val membership = access.membershipOf(id, null) ?: return
        val lastSequences = buildMap {
            for (member in membership.members) {
                val derived = Replica.of(member.device)
                put(derived, lastSequenceOf(id, derived))
                if (member.replica.isNotEmpty() && !Replica.isDerived(member.replica)) {
                    put(member.replica, lastSequenceOf(id, member.replica))
                }
            }
        }
        val state = access.setGrants(id, grants, lastSequences) ?: return
        onMembershipChanged(id, state, from = null, access = access)
    }

    /**
     * Removes the member [target] from [documentId] (this device is the owner): the document gets a
     * new key, given to the other members; the device removed cannot follow it anymore.
     */
    public suspend fun removeMember(documentId: String, target: String) {
        val access = sharingOf(documentId)
        val member = access.membershipOf(documentId, null)?.memberOf(target) ?: return
        val derived = lastSequenceOf(documentId, Replica.of(target))
        val former = if (member.replica.isNotEmpty() && !Replica.isDerived(member.replica)) lastSequenceOf(documentId, member.replica) else 0L
        val state = access.remove(documentId, target, derived, former) ?: return
        onMembershipChanged(documentId, state, from = null, access = access)
    }

    /**
     * Stops sharing the document [documentId]: the owner ends the sharing for every device (each one
     * keeps its copy), another device leaves it (the owner removes it). Its connections are closed.
     */
    public suspend fun unshare(documentId: String) {
        val access = sharingOf(documentId)
        val state = access.stateOf(documentId, null)
        // The own sharing only: a document in shared folders stays reached through them
        val own = linksOf(documentId).filter { it.access === access && it.via == null }
        if (state?.owner == device && state.members != null) {
            access.end(documentId)?.let { onMembershipChanged(documentId, it, from = null, access = access) }
        } else {
            own.filter { it.authorized }.forEach { it.trySend(Leave) }
        }
        if (access === sharing) {
            sharing.forget(documentId, null)
        } else {
            val inSpace = sharing.through(documentId).keys
            spaceSharing?.forget(documentId)
            inSpace.forEach { id -> linksOf(id).filter { it.via == documentId }.forEach { closeSoon(it) } }
        }
        joinStates.update { it - documentId }
        // The addresses of the devices no longer members of any document go
        scope.launch { saveAddresses() }
        // The last messages first
        own.forEach { closeSoon(it) }
    }

    /** The last operation of [replica] on [documentId] this device has. */
    private suspend fun lastSequenceOf(documentId: String, replica: String): Long {
        spaces?.takeIf { it.has(documentId) }?.let { return it.lastApplied(documentId, replica) }
        val open = documents.open(documentId) ?: return 0L
        return try {
            open.edit { it.lastApplied(replica) }
        } finally {
            documents.close(open)
        }
    }

    /**
     * What this device connects with (see [connect]): the keys of the documents, the current one
     * first, and the invitations it joins with; [announced]: what it announces, also the invitations
     * it gives (as the owner).
     */
    internal suspend fun reachable(announced: Boolean): List<TagMatch> {
        val documents = sharing.reachable(announced)
        if (spaceSharing == null) return documents
        // A document through a space: when wanted only, and never announced (its space is); its own
        // sharing as any document's
        val wanted = wantedDocuments.value
        val kept = documents.filter { it.via == null || (!announced && it.documentId in wanted) }
        return kept + spaceSharing.spaces.reachable(announced)
    }

    /**
     * The tag the devices sharing [documentId] announce it by: the one of its shared folder for a
     * document of a shared folder (whose documents are not announced each, see [reachable]),
     * `null` otherwise (its own).
     */
    public suspend fun announcedTagOf(documentId: String): String? {
        val access = sharing.accessOf(documentId) ?: return null
        if (access.own != null) return null
        val space = access.spaces.firstOrNull()?.space ?: return null
        return spaceSharing?.spaces?.stateOf(space)?.key?.tag
    }

    /**
     * The tag the devices reaching [documentId] with [key] announce it by: the one of the shared
     * folder [key] is of (a key of the document through that folder), `null` for a key of its own
     * sharing (announced itself).
     */
    public suspend fun announcedTagOf(documentId: String, key: DocumentKey): String? {
        val access = sharing.accessOf(documentId) ?: return null
        val space = access.spaces.firstOrNull { state -> state.keys.any { it.documentKey == key } }?.space ?: return null
        return spaceSharing?.spaces?.stateOf(space)?.key?.tag
    }

    /** The tags this device answers to on the network (see [DocumentKey.tag]). */
    public suspend fun announcedTags(): Set<String> = reachable(announced = true).mapTo(mutableSetOf()) { it.key.tag }

    /** The documents and keys to connect with, and the documents joined (see [connect]). */
    public suspend fun connectionKeys(): List<Pair<String, DocumentKey>> = reachable(announced = false).map { it.documentId to it.key }

    /**
     * What this device connects with, by access (see [connectionKeys]): a document reached through
     * its own sharing and through a shared folder is two, each with its keys, its members and the
     * tag its devices announce it by (see `docs/plans/shared-access.md`).
     */
    public suspend fun connectionAccesses(): List<ConnectionAccess> {
        val spaces = spaceSharing?.spaces
        return reachable(announced = false).groupBy { it.documentId to it.via }.map { (of, matches) ->
            val (documentId, via) = of
            val joining = matches.all { it is TagMatch.Joining }
            val ofSpace = spaces?.stateOf(documentId) != null
            val membership = when {
                joining -> null
                ofSpace -> spaces?.membershipOf(documentId)
                else -> sharing.membershipOf(documentId, via)
            }
            val announced = via?.let { spaces?.stateOf(it)?.key?.tag }
            ConnectionAccess(documentId, matches.map { it.key }.distinct(), membership, announced)
        }
    }

    /** Joins the document of [invitation]: the owner admits this device when it reaches it (see [connect]). */
    public suspend fun join(invitation: Invitation) {
        // A shared folder: where its root goes as chosen already (see joinSpace), in a new folder by default
        if (invitation.kind != InvitationKind.DOCUMENT) {
            return joinSpace(invitation, mutex.withLock { spaceRoots[invitation.documentId] } ?: SpaceRoot.NewFolder)
        }
        // Joined already (the invitation opened again): nothing to wait for
        if (sharing.membershipOf(invitation.documentId, null)?.memberOf(device) != null) {
            joinStates.update { it + (invitation.documentId to JoinStatus.ADMITTED) }
            return
        }
        sharing.startJoining(invitation)
        joinStates.update { it + (invitation.documentId to JoinStatus.LOOKING_FOR_OWNER) }
    }

    /**
     * Joins the shared folder of [invitation] (see `docs/plans/shared-folders.md`), its root going where
     * [root] says once the owner admits this device; nothing when the application keeps no spaces.
     */
    public suspend fun joinSpace(invitation: Invitation, root: SpaceRoot) {
        val spaceSharing = spaceSharing ?: return
        // Joined already (the invitation opened again): nothing to wait for, the root stays where it is
        if (spaceMemberships.value[invitation.documentId]?.memberOf(device) != null) {
            joinStates.update { it + (invitation.documentId to JoinStatus.ADMITTED) }
            return
        }
        mutex.withLock { spaceRoots[invitation.documentId] = root }
        spaceSharing.spaces.startJoining(invitation)
        joinStates.update { it + (invitation.documentId to JoinStatus.LOOKING_FOR_OWNER) }
    }

    /**
     * Shares [rootFolderId] (a folder, `null`: the library) as a shared folder, this device its
     * owner (see `docs/plans/shared-folders.md`): its identifier, to invite with ([invite]), or `null` when
     * the application keeps no spaces or the folder is in a space or holds one.
     */
    public suspend fun shareSpace(rootFolderId: String?): String? {
        replica()
        val library = spaces ?: return null
        val spaceSharing = spaceSharing ?: return null
        // Inside other shared folders: as each one allows (its owner, or a member it granted)
        val around = rootFolderId?.let { library.spacesOf(it) }.orEmpty()
        if (around.any { !spaceSharing.mayShareItem(it.id) }) return null
        val space = library.share(rootFolderId) ?: return null
        spaceSharing.share(space.id, ownFormerReplica(space.id), deviceName())
        nameSpacesAround(space.id)
        return space.id
    }

    /**
     * The shared folder [spaceId] inside other ones: each one names it ([ShareItem] of its root,
     * when this device may), and it names each one ([SpaceRef], when this device owns it), so that
     * the members of each take the membership of the other (see `docs/plans/shared-access.md`).
     */
    private suspend fun nameSpacesAround(spaceId: String) {
        val library = spaces ?: return
        val spaceSharing = spaceSharing ?: return
        val root = library.spaces().firstOrNull { it.id == spaceId }?.rootFolderId ?: return
        val owner = spaceSharing.spaces.stateOf(spaceId)?.owner ?: return
        for (outer in library.spacesOf(root)) {
            val outerOwner = spaceSharing.spaces.stateOf(outer.id)?.owner ?: continue
            if (spaceSharing.mayShareItem(outer.id)) library.shareItem(outer.id, root, spaceId, owner)
            if (owner != device) continue
            val named = spaceSharing.spaces.membershipOf(spaceId)?.spaces?.firstOrNull { it.space == outer.id }
            if (named?.owner == outerOwner && named.writesUpTo == null) continue
            spaceSharing.spaces.nameSpace(spaceId, SpaceRef(outer.id, outerOwner))?.let { onMembershipChanged(spaceId, it, from = null, access = spaceSharing.spaces) }
        }
    }

    /**
     * Gives every document of the spaces kept its sharing from its space (see [SpaceSharing.follow]):
     * once the [SpaceLibrary] is started, the documents still to come among them.
     */
    public suspend fun followSpaces() {
        val library = spaces ?: return
        val spaceSharing = spaceSharing ?: return
        for (space in library.spaces()) spaceSharing.follow(space.id)
        for (space in library.spaces()) nameSpacesAround(space.id)
    }

    /**
     * Serves a channel another device opened to this one (see [SyncTransport.incoming]). Anyone
     * may open one: 16 at once until they show they have a key (the others are closed
     * at once), their first frame within the time a connection is lost in, and small frames until
     * the device is authorized.
     */
    public fun accept(channel: SyncChannel): Job = scope.launch {
        // Too many devices not known yet: refused at once
        if (!strangers.tryAcquire()) {
            channel.close()
            return@launch
        }
        var stranger = true
        val known = {
            if (stranger) {
                stranger = false
                strangers.release()
            }
        }
        try {
            val open = receiveLive(channel, WireHello.MAX_SIZE)?.let(WireHello::decode) ?: return@launch
            val (match, access) = matchOf(open.tag) ?: return@launch
            // A device joins through the owner only
            if (match is TagMatch.Joining) return@launch
            val localHello = WireHello(tag = match.key.tag)
            channel.send(localHello.encode())
            val negotiated = localHello.negotiate(open)
            diagnostics.onHandshake(match.documentId, match.via, negotiated ?: PROTOCOL_VERSION, negotiated != null)
            if (negotiated == null) {
                otherVersion.value = true
                return@launch
            }
            run(Link(channel, match, opened = false, access), if (access === sharing) acquire(match.documentId) else null, known)
        } catch (_: SyncException) {
            // Refused or lost before it started
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // What it sent made the start fail (see run)
        } finally {
            known()
            channel.close()
        }
    }

    /**
     * Works on the document [documentId] through [channel] (opened to a device that has it) with
     * the key [key]: a key of the document, or the one of the invitation this device joins with.
     */
    public fun connect(channel: SyncChannel, documentId: String, key: DocumentKey): Job = scope.launch {
        try {
            val (match, access) = matchOf(key.tag)?.takeIf { it.first.documentId == documentId } ?: return@launch
            val localHello = WireHello(tag = key.tag)
            channel.send(localHello.encode())
            val remoteHello = receiveLive(channel, WireHello.MAX_SIZE)?.let(WireHello::decode) ?: return@launch
            if (remoteHello.tag != key.tag) return@launch
            val negotiated = localHello.negotiate(remoteHello)
            diagnostics.onHandshake(documentId, match.via, negotiated ?: PROTOCOL_VERSION, negotiated != null)
            if (negotiated == null) {
                otherVersion.value = true
                return@launch
            }
            run(Link(channel, match, opened = true, access), if (access === sharing) acquire(documentId) else null)
        } catch (_: SyncException) {
            // Refused or lost before it started
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // What it sent made the start fail (see run)
        } finally {
            channel.close()
        }
    }

    /**
     * What the connection with the device [device] about [documentId] goes through now, `null`
     * when they are not connected.
     */
    public suspend fun routeOf(documentId: String, device: String): Route? =
        connections.firstOrNull { it.documentId == documentId && it.authorized && it.peer?.device == device }?.channel?.route

    /** What the connection of [tag] is about, and the sharing it is decided by: a document's, or a shared folder's. */
    private suspend fun matchOf(tag: String): Pair<TagMatch, DocumentSharing>? {
        sharing.match(tag)?.let { return it to sharing }
        val spaces = spaceSharing?.spaces ?: return null
        return spaces.match(tag)?.let { it to spaces }
    }

    /** The sharing [id] is decided by: of a shared folder when it is one, of a document otherwise. */
    private suspend fun sharingOf(id: String): DocumentSharing =
        spaceSharing?.spaces?.takeIf { it.stateOf(id) != null } ?: sharing

    /** Current mailbox key derived from [id]'s active MLS epoch (or fallback document key). */
    internal suspend fun mailboxKeyOf(id: String): MailboxKey? =
        sharingOf(id).stateOf(id, null)?.let { it.mailboxForEpoch(it.epoch) }

    /** Closes every connection. */
    public suspend fun stop() {
        connections.all().forEach { it.channel.close() }
    }

    // ==========================================================
    // Documents
    // ==========================================================

    /**
     * A document being synchronized: its session, and the connections receiving its operations
     * (only touched on the thread of the document).
     */
    private inner class DocumentSync(val open: OpenDocument) {
        /** Connections using it (under [mutex]). */
        var users = 1
        val links = mutableListOf<Link>()

        /** The connection whose operations are being applied (they are not sent back to it). */
        var receivingFrom: Link? = null

        val observer = ChangeObserver { committed ->
            // The ones this device makes meanwhile (e.g. merging them, see ChangeOrigin.MERGE) go to it too
            for (link in links) if (link !== receivingFrom || committed.origin != ChangeOrigin.REMOTE) link.offer(committed.operation)
            tellLater()
        }

        /** Says again what this device has, once the changes stop for [QUIET_MS] (see [tellVersions]). */
        var telling: Job? = null

        /** Starts again the wait before saying what this device has (on the thread of the document). */
        fun tellLater() {
            telling?.cancel()
            telling = scope.launch {
                delay(QUIET_MS)
                tellVersions(this@DocumentSync)
            }
        }

        /**
         * The proofs of the last operations signed here or received (under [proofsLock]): the
         * others are read from the store.
         */
        private val recentProofs = LinkedHashMap<OperationId, OperationProof>()
        private val proofsLock = Mutex()

        suspend fun remember(proofs: Map<OperationId, OperationProof>) = proofsLock.withLock {
            recentProofs.putAll(proofs)
            while (recentProofs.size > RECENT_PROOFS) recentProofs.remove(recentProofs.keys.first())
        }

        /** The proofs of the operations [ids] of the other devices (the ones without one left out). */
        suspend fun proofsOf(ids: List<OperationId>): Map<OperationId, OperationProof> {
            val found = proofsLock.withLock { ids.mapNotNull { id -> recentProofs[id]?.let { id to it } }.toMap() }
            val missing = ids.filter { it !in found }
            if (missing.isEmpty()) return found
            return found + open.proofs(missing).mapNotNull { (id, bytes) -> OperationProof.decode(bytes)?.let { id to it } }
        }

        /** The proof of [operation], made by this device: signed now (once). */
        suspend fun ownProof(operation: Operation): OperationProof {
            proofsLock.withLock { recentProofs[operation.id] }?.let { return it }
            val id = operation.id
            val proof = OperationProof.sign(identity, open.document.id, id.replica, id.sequence, SyncCodec.encodeOperation(operation))
            remember(mapOf(id to proof))
            return proof
        }
    }

    /** The document [documentId] being synchronized, or `null` when this device does not have it. */
    private suspend fun acquire(documentId: String): DocumentSync? = mutex.withLock {
        syncs[documentId]?.let { return it.also { it.users++ } }
        val open = documents.open(documentId) ?: return null
        start(open)
    }

    /** The document of [snapshot], received: stored (unless it arrived meanwhile), then synchronized. */
    private suspend fun adopt(snapshot: DocumentSnapshot, base: Map<String, Long>): DocumentSync = mutex.withLock {
        syncs[snapshot.id]?.let { return it.also { it.users++ } }
        val open = documents.open(snapshot.id) ?: run {
            // A document of a shared folder goes where the folder has it
            val placed = spaces?.folderOf(snapshot.id)
            val folder = if (placed != null) placed.getOrNull() else receivedFolder()
            documents.insert(snapshot.toDocument(documents.strokeModeller), folder, base)
        }
        start(open)
    }

    private suspend fun start(open: OpenDocument): DocumentSync {
        val sync = DocumentSync(open)
        open.edit { it.addObserver(sync.observer) }
        syncs[open.document.id] = sync
        return sync
    }

    private suspend fun release(sync: DocumentSync) {
        val last = mutex.withLock {
            sync.users--
            (sync.users == 0).also { if (it) syncs.remove(sync.open.document.id) }
        }
        if (!last) return
        sync.open.edit {
            it.removeObserver(sync.observer)
            sync.telling?.cancel()
        }
        documents.close(sync.open)
    }

    private suspend fun linksOf(documentId: String): List<Link> = connections.ofDocument(documentId)

    /**
     * Says what this device has of the document of [sync] (its version vector) on its connections
     * caught up that were told another one: the members staying connected compact their logs (see
     * [compact]) without waiting to connect again.
     */
    private suspend fun tellVersions(sync: DocumentSync) {
        sync.open.edit { session ->
            val vector = session.versionVector
            for (link in sync.links) {
                if (!link.caughtUp || link.toldVersions == vector) continue
                link.toldVersions = vector
                link.trySend(KnownVersions(mapOf(device to vector)))
            }
        }
    }

    // ==========================================================
    // Connections
    // ==========================================================

    /** A connection about the document of [match] (a key of it, or an invitation), [opened] by this device or by the other one. */
    private inner class Link(
        val channel: SyncChannel,
        val match: TagMatch,
        override val opened: Boolean,
        val access: DocumentSharing = sharing
    ) : ManagedConnection {
        override val documentId: String get() = match.documentId

        /** A connection about a shared folder ([documentId] its space): its catalog travels, not a document. */
        override val space: Boolean get() = access !== sharing

        /** The access of the document it is about: the shared folder it goes through, `null` for the document's own sharing (see [DocumentAccess]). */
        override val via: String? get() = match.via

        override val peerDevice: String? get() = peerHello?.device

        /** Highest epoch known to have been reached or sent to the peer on this link. */
        var peerEpoch: Int = 0

        /** The changes of the catalog received and not applied yet (waiting for the ones before, or for the membership). */
        val catalogPending = mutableListOf<Pair<CatalogOperation, OperationProof>>()

        /**
         * How many operations of each replica wait on this connection ([deferred], [catalogPending]),
         * counted on the receiving coroutine as they change: read by [waitingOf] from any other.
         */
        var waitingCount: Map<String, Int> = emptyMap()

        fun recountWaiting() {
            waitingCount = (deferred.map { it.operation.id.replica } + catalogPending.map { it.first.id.replica }).groupingBy { it }.eachCount()
        }

        /** The last change of every replica of the catalog the other device has (sent, or it had them). */
        val catalogSent = mutableMapOf<String, Long>()

        /** The changes of the catalog made here are sent as they are made (the missed ones were sent). */
        var catalogCaughtUp = false

        /** Sends the changes of the catalog in order (the ones missed, then the ones made). */
        val catalogLock = Mutex()

        /** The messages but [Ping]s received (see [scheduleIdleClose]). */
        var activity = 0L

        /** Closes this connection about a document of a shared folder once idle (see [scheduleIdleClose]). */
        var idleCheck: Job? = null

        /** The connection is over (see [detach]). */
        override var closed = false
        val tag: String get() = match.key.tag
        var sync: DocumentSync? = null
        var peer: Peer? = null
        var peerHello: Hello? = null

        /** The challenge of this device (see [Challenge]). */
        val nonce: ByteArray = CryptographyRandom.nextBytes(NONCE_SIZE)

        /** The other device is a member, its identity proven: the document is exchanged. */
        override var authorized = false

        /** The device of this connection waits for the owner to approve it (see [joinRequests]). */
        var request: JoinRequest? = null

        /** The other device has a more recent membership: it comes before the other device is checked. */
        var waitingMembership = false

        /** When the last frame came (it says the connection is alive). */
        override var receivedAt = currentTimeMillis()

        /** What to send, in order (bounded backpressure). */
        val outbox = Channel<Outgoing>(OUTBOX_CAPACITY)

        /** Ephemeral presence frames queued separately with drop-oldest semantics. */
        val presenceOutbox = presenceRelay.newChannel()

        /** Queued resource chunk requests streamed concurrently under [resourceUploads]. */
        val resourceRequests = Channel<ResourceAsk>(Channel.UNLIMITED)

        /**
         * The connection closes soon (see [closeSoon]): what was queued goes, nothing more is queued.
         * A device removed from the access is told, and given nothing after: not the new epoch of the
         * access (an application of its own would keep it and follow the document), nor the changes.
         */
        var closing = false

        /** Why this device closes the connection, told to the other one as it does (see [Closing]). */
        var closingReason: ClosingReason? = null

        /** Seals and opens the operations with the key of this connection. */
        val seal = OperationSeal(match.key)

        suspend fun send(message: SyncMessage) {
            if (closing || closed) return
            if (message is PresenceMessage) {
                presenceOutbox.trySend(message)
            } else {
                try {
                    outbox.send(OutgoingMessage(message))
                } catch (_: ClosedSendChannelException) {
                }
            }
        }

        fun trySend(message: SyncMessage) {
            if (closing || closed) return
            if (message is PresenceMessage) {
                presenceOutbox.trySend(message)
            } else {
                outbox.trySend(OutgoingMessage(message))
            }
        }

        /** Sends [operations] applied here non-blockingly from observer callbacks. */
        fun sendOperations(operations: List<Operation>) {
            if (!closing && !closed) outbox.trySend(OutgoingOperations(operations))
        }

        /** Sends [operations] during catch-up with suspension backpressure. */
        suspend fun sendOperationsBatch(operations: List<Operation>) {
            if (closing || closed) return
            try {
                outbox.send(OutgoingOperations(operations))
            } catch (_: ClosedSendChannelException) {
            }
        }

        /** The last operation of every replica the other device has (sent, or it had them). */
        val sent = mutableMapOf<String, Long>()

        // On the thread of the document:
        /** The operations made here are sent as they are made (the missed ones were sent). */
        var caughtUp = false

        /** What this device last said it has of the document on this connection (see [tellVersions]). */
        var toldVersions: Map<String, Long>? = null
        val waiting = mutableListOf<Operation>()

        /** Operations received before the ones they follow. */
        val pending = mutableListOf<Operation>()

        /** Operations of devices not in the membership known here (on the receiving coroutine): applied once it comes. */
        val deferred = mutableListOf<Received>()

        // On the receiving coroutine:
        val requested = mutableSetOf<String>()
        val receiving = mutableMapOf<String, Receiving>()

        /** The items of the other device not the same here, by key with their versions, and the ones asked for (under [attachmentLock]). */
        val offered = mutableMapOf<String, ItemVersion>()
        val asked = mutableSetOf<String>()
        val attachmentLock = Mutex()

        /** The items beside the document asked for, sent one at a time ([sendAttachment]). */
        val attachmentRequests = Channel<AttachmentAsk>(Channel.UNLIMITED)

        /** The parts of the items queued and not sent yet: a few at a time (a long audio is not read at once). */
        val attachmentParts = Semaphore(ATTACHMENT_PARTS_AHEAD)

        /** [operation] was applied to the document (on its thread). */
        fun offer(operation: Operation) {
            if (caughtUp) sendOperations(listOf(operation)) else if (!closing) waiting.add(operation)
        }
    }

    /** What a connection sends: a message, or operations applied here (sealed when they are sent). */
    private sealed interface Outgoing

    private class OutgoingMessage(val message: SyncMessage) : Outgoing

    private class OutgoingOperations(val operations: List<Operation>) : Outgoing

    /** An item beside the document being received: [received] of its [size] bytes, at [version]. */
    private class Receiving(val receiver: AttachmentReceiver, val item: ItemVersion, val hash: Sha256) {
        val version: String get() = item.version
        val size: Long get() = item.size
        var received = 0L
    }

    /**
     * The next frame of [channel], at most [maxSize] bytes; `null` when it is closed or silent for
     * too long (lost, see [keepAliveMs]).
     */
    private suspend fun receiveLive(channel: SyncChannel, maxSize: Int): ByteArray? =
        if (keepAliveMs > 0) withTimeoutOrNull(keepAliveMs * 3) { channel.receive(maxSize) } else channel.receive(maxSize)

    /** Works through [link]; [known] runs at each frame decrypted (the other device has the key). */
    private suspend fun run(link: Link, initial: DocumentSync?, known: () -> Unit = {}) {
        link.sync = initial
        connections.add(link)
        val sender = scope.launch { send(link) }
        val resourceStreamer = scope.launch {
            try {
                for (ask in link.resourceRequests) {
                    resourceUploads.withPermit { streamResource(link, ask) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                link.channel.close()
            }
        }
        val transfers = attachments?.let {
            scope.launch {
                try {
                    for (ask in link.attachmentRequests) sendAttachment(link, ask)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // Asked for what cannot be sent: the connection closes (see below)
                    link.channel.close()
                }
            }
        }
        try {
            if (link.match is TagMatch.Joining) joinStates.update { it + (link.documentId to JoinStatus.LOOKING_FOR_OWNER) }
            link.send(Challenge(link.nonce))
            while (true) {
                // Closed, or silent for too long: lost. Small frames until the other device is authorized
                val frame = receiveLive(link.channel, if (link.authorized) MAX_FRAME_SIZE else HANDSHAKE_FRAME_SIZE) ?: break
                known()
                link.receivedAt = currentTimeMillis()
                val message = SyncCodec.decode(frame)
                if (message != null && message != Ping) link.activity++
                if (message == null) {
                    // Of another version of the application: skipping it would leave the
                    // operations after it waiting for ever
                    otherVersion.value = true
                    break
                }
                handle(link, message)
            }
        } catch (_: SyncException) {
            // The connection is lost: what was missed is exchanged at the next one
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // What the other device sent made its handling fail: its connection closes, this device
            // and its other connections go on (what another device sends is untrusted)
        } finally {
            val reason = link.closingReason
            diagnostics.onLinkClosed(link.documentId, link.via, reason?.name)
            if (reason == null) sender.cancel() else withContext(NonCancellable) {
                // Told last, alone on the channel
                sender.cancelAndJoin()
                withTimeoutOrNull(CLOSE_DELAY_MS) { runCatching { link.channel.send(SyncCodec.encode(Closing(reason))) } }
            }
            resourceStreamer.cancel()
            transfers?.cancel()
            link.channel.close()
            withContext(NonCancellable) { detach(link) }
        }
    }

    private suspend fun detach(link: Link) {
        link.closed = true
        link.outbox.close()
        link.presenceOutbox.close()
        link.resourceRequests.close()
        link.idleCheck?.cancel()
        // A member no longer connected about a space: its heads count no more
        if (link.space && link.authorized) scope.launch { recomputeWanted() }
        // Gone before the owner approved it
        link.request?.let { request ->
            requests.update { it - request }
            request.decision.complete(false)
        }
        // Kept by the extension to go on later, with the hash of what came
        link.receiving.forEach { (key, receiving) ->
            receiving.receiver.cancel()
            keepPartialHash(link.documentId, key, receiving)
        }
        link.receiving.clear()
        connections.remove(link)
        presenceRelay.detach(link)
        link.peer?.let { peer -> connected.update { it - peer } }
        val sync = link.sync ?: return
        sync.open.edit { sync.links.remove(link) }
        release(sync)
    }

    /** Sends the messages of [link], the operations the other device has not got only. */
    private suspend fun send(link: Link) {
        try {
            var held: Outgoing? = null
            while (true) {
                val item: Outgoing = held ?: run {
                    val immediate: Outgoing? = link.outbox.tryReceive().getOrNull()
                        ?: link.presenceOutbox.tryReceive().getOrNull()?.let(::OutgoingMessage)
                    if (immediate != null) {
                        immediate
                    } else if (keepAliveMs > 0) {
                        withTimeoutOrNull(keepAliveMs) {
                            select<Outgoing?> {
                                link.outbox.onReceiveCatching { it.getOrNull() }
                                link.presenceOutbox.onReceiveCatching { it.getOrNull()?.let(::OutgoingMessage) }
                            }
                        } ?: OutgoingMessage(Ping)
                    } else {
                        select<Outgoing?> {
                            link.outbox.onReceiveCatching { it.getOrNull() }
                            link.presenceOutbox.onReceiveCatching { it.getOrNull()?.let(::OutgoingMessage) }
                        }
                    } ?: break
                }
                held = null
                val frame = when (item) {
                    is OutgoingOperations -> {
                        // With the operations waiting after them
                        val batch = item.operations.toMutableList()
                        while (batch.size < MAX_BATCH) {
                            val next = link.outbox.tryReceive().getOrNull() ?: break
                            if (next is OutgoingOperations) batch += next.operations else {
                                held = next
                                break
                            }
                        }
                        val missing = batch.filter { operation ->
                            val id = operation.id
                            (id.sequence > (link.sent[id.replica] ?: 0L)).also { if (it) link.sent[id.replica] = id.sequence }
                        }
                        val sealed = seal(link, missing)
                        if (sealed.isEmpty()) continue
                        Operations(sealed)
                    }
                    is OutgoingMessage -> item.message
                }
                link.channel.send(SyncCodec.encode(frame))
                if (frame is AttachmentPart) link.attachmentParts.release()
            }
        } catch (_: SyncException) {
            link.channel.close()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Asked for what cannot be sent (see run)
            link.channel.close()
        }
    }

    private suspend fun handle(link: Link, message: SyncMessage) {
        // Before the other device is checked: the handshake only
        if (!link.authorized && message !is Challenge && message !is Hello && message !is MembershipMessage &&
            message !is MlsWelcome && message !is MlsCommit && message !is JoinRefused && message !is Ping
        ) return
        when (message) {
            is Challenge -> sendHello(link, message.nonce)
            is Hello -> onHello(link, message)
            is MembershipMessage -> onMembership(link, message.membership)
            is MembershipQuery -> onMembershipQuery(link, message.version)
            is AccessMembership -> onAccessMembership(link, message)
            is MlsWelcome -> onMlsWelcome(link, message)
            JoinRefused -> onRefused(link)
            is MlsCommit -> onMlsCommit(link, message)
            Leave -> onLeave(link)
            is KnownVersions -> onKnownVersions(link, message.versions)
            is Snapshot -> onSnapshot(link, message.snapshot, message.base)
            is Operations -> if (!link.space) onOperations(link, message.operations.map { open(link, it) })
            is CatalogOperations -> onCatalogOperations(link, message.operations)
            is DocumentHeads -> onDocumentHeads(link, message.heads)
            is ResourceRequest -> message.asks.forEach { link.resourceRequests.trySend(it) }
            is ResourceChunk -> onResourceChunk(link, message)
            is ResourceMissing -> link.requested.remove(message.id)
            is PresenceMessage -> onPresence(link, message)
            is Closing -> onClosing(link, message.reason)
            is AttachmentVersions -> onAttachmentVersions(link, message.versions)
            is AttachmentRequest -> message.asks.forEach { link.attachmentRequests.trySend(it) }
            is AttachmentPart -> onAttachmentPart(link, message)
            is DeviceAddresses -> onDeviceAddresses(link, message.addresses)
            Ping -> Unit
        }
    }

    // ==========================================================
    // Who the other device is
    // ==========================================================

    /** Says who this device is, signing the challenge [peerNonce] of the other one. */
    private suspend fun sendHello(link: Link, peerNonce: ByteArray) {
        replica()
        val state = link.access.stateOf(link.documentId, link.via)
        val vector = if (link.space) {
            spaces?.takeIf { it.has(link.documentId) }?.versionVector(link.documentId)
        } else {
            link.sync?.open?.edit { it.versionVector }
        }
        val proof = identity.sign(helloProof(peerNonce, link.tag, device))
        val keyPackage = if (link.match is TagMatch.Joining) link.access.generateKeyPackage() else ByteArray(0)
        link.send(
            Hello(
                name = deviceName(),
                versionVector = vector.orEmpty(),
                hasDocument = vector != null,
                device = device,
                proof = proof,
                membershipVersion = state?.members?.version ?: 0,
                epoch = state?.epoch ?: 0,
                addresses = own.value.values.toList(),
                keyPackage = keyPackage
            )
        )
    }

    private suspend fun onHello(link: Link, hello: Hello) {
        if (link.peerHello != null) return
        if (hello.device == device) {
            link.channel.close()
            return
        }
        // Who it says it is, proven: it signed the challenge of this connection
        if (!DeviceIdentity.verify(hello.device, helloProof(link.nonce, link.tag, hello.device), hello.proof)) {
            diagnostics.onFrameRejected(link.documentId, "invalid hello proof")
            link.channel.close()
            return
        }
        link.peerHello = hello
        link.peerEpoch = hello.epoch
        when (val match = link.match) {
            is TagMatch.Grant -> onJoinRequest(link, match.grant, hello)
            // The owner of the invitation, admitting this device or not
            is TagMatch.Joining -> if (DeviceIdentity.fingerprint(hello.device) != match.invitation.owner) link.channel.close() else waitingApproval(link)
            is TagMatch.Member -> {
                val state = link.access.stateOf(link.documentId, link.via)
                val membership = link.access.membershipOf(link.documentId, link.via)
                val mine = membership?.version ?: 0
                if (state != null && mine > hello.membershipVersion && (state.epoch == hello.epoch || membership?.memberOf(hello.device) == null || membership.ended)) {
                    state.membership?.let { link.send(MembershipMessage(it)) }
                }
                if (hello.membershipVersion > mine) link.waitingMembership = true else authorize(link)
            }
        }
    }

    /** The other device of [link] works on the document if it is a member of it (the connection is closed otherwise). */
    private suspend fun authorize(link: Link) {
        val hello = link.peerHello ?: return
        if (link.authorized) return
        val state = link.access.stateOf(link.documentId, link.via)
        val membership = state?.members
        if (state == null || membership == null || membership.ended || membership.memberOf(hello.device) == null) {
            link.channel.close()
            return
        }
        link.authorized = true
        // Peer still on an older MLS epoch: send ordered commits from its epoch to current
        if (hello.epoch in 1 until state.epoch && !link.closing) {
            for ((fromEpoch, saved) in MembershipCoordinator.commitsFrom(state, hello.epoch)) {
                val commitBytes = decodeBase64Url(saved.commit) ?: continue
                link.send(MlsCommit(fromEpoch, commitBytes, saved.membership))
                if (fromEpoch + 1 > link.peerEpoch) link.peerEpoch = fromEpoch + 1
            }
        }
        if (hello.hasDocument && !link.space) sharing.recordVersions(link.documentId, link.via, mapOf(hello.device to hello.versionVector))
        workWith(link, hello)
    }

    /** The other device of [link], a member, works on the document with this one. */
    private suspend fun workWith(link: Link, hello: Hello) {
        val twin = connections.findTwin(link, hello.device)
        // Two connections with the same device (both connected to the other at once): one is enough.
        // Not when the other one is silent: maybe lost (the device started again), it closes itself.
        val alive = keepAliveMs == 0L || twin != null && currentTimeMillis() - twin.receivedAt < keepAliveMs * 3 / 2
        if (twin != null && alive) {
            val surplus = connections.surplusOf(link, twin, device, hello.device)
            surplus?.channel?.close()
            if (surplus === link) return
        }
        link.sent.putAll(hello.versionVector)
        val peer = Peer(link.documentId, Replica.of(hello.device), hello.name, hello.device)
        link.peer = peer
        connected.update { it + peer }
        exchangeAddresses(link, hello)
        // The next presence whole, for the device arrived
        presenceRelay.resetWhole(link.documentId)
        if (link.space) {
            catchUpSpace(link, hello)
            return
        }
        // A document through a shared folder: closed once idle and no longer wanted
        if (link.via != null) scheduleIdleClose(link)
        // The memberships of its other accesses, before its operations: the other device checks theirs
        sendOtherMemberships(link)
        // Without the document: it comes with the snapshot
        val sync = link.sync ?: return
        catchUp(link, sync, hello)
    }

    /** A more recent membership, from the owner through any device: followed. */
    private suspend fun onMembership(link: Link, signed: SignedMembership) {
        // Not before a device joining is admitted
        if (!link.authorized && !link.waitingMembership) return
        val adopted = link.access.adopt(link.documentId, link.via, signed)
        if (adopted != null) {
            link.access.stateOf(link.documentId, link.via)?.let { state -> onMembershipChanged(link.documentId, state, from = link, access = link.access) }
            resumeAfterMembershipUpdate(link)
        } else {
            val mine = link.access.membershipOf(link.documentId, link.via)?.version ?: 0L
            val needed = link.peerHello?.membershipVersion ?: 0L
            if (link.waitingMembership && mine >= needed) resumeAfterMembershipUpdate(link)
        }
    }

    private suspend fun resumeAfterMembershipUpdate(link: Link) {
        if (link.waitingMembership) {
            link.waitingMembership = false
            authorize(link)
        }
        if (link.space) applyCatalog(link)
        val deferred = link.deferred.toList()
        link.deferred.clear()
        if (deferred.isNotEmpty()) onOperations(link, deferred) else link.recountWaiting()
    }

    /** The other device has an older membership than this one: the more recent one or ordered MLS commits. */
    private suspend fun onMembershipQuery(link: Link, version: Long) {
        val state = link.access.stateOf(link.documentId, link.via) ?: return
        if (link.peerEpoch in 1 until state.epoch && !link.closing) {
            val targetDevice = link.peerHello?.device
            val active = state.members
            if (targetDevice != null && active != null && !active.ended && active.memberOf(targetDevice) != null) {
                for ((fromEpoch, saved) in MembershipCoordinator.commitsFrom(state, link.peerEpoch)) {
                    val commitBytes = decodeBase64Url(saved.commit) ?: continue
                    link.send(MlsCommit(fromEpoch, commitBytes, saved.membership))
                    if (fromEpoch + 1 > link.peerEpoch) link.peerEpoch = fromEpoch + 1
                }
            }
        }
        if ((state.members?.version ?: 0) > version) state.membership?.let { link.send(MembershipMessage(it)) }
    }

    /**
     * The membership of an access of [documentId] changed ([state], of the access through
     * [SharingState.space]): to the other devices on that access, the devices no longer members of
     * it disconnected from it, the new epoch commits to its members; this device follows it (it may read
     * only, be removed, see the sharing end). The other accesses of the document stay as they are:
     * their connections are not told, and a device still a member of one keeps working through it.
     */
    private suspend fun onMembershipChanged(documentId: String, state: SharingState, from: Link?, access: DocumentSharing = sharing) {
        val membership = state.members ?: return
        val signed = state.membership ?: return
        val via = if (access === sharing) state.space else null
        val ofAccess = linksOf(documentId).filter { it.access === access && it.via == via }
        val targets = ofAccess.filter { it.authorized && it !== from }
        targets.forEach { it.send(MembershipMessage(signed)) }
        // The devices on the other accesses of the document check the operations of its members
        if (access === sharing) {
            linksOf(documentId).filter { it.authorized && !it.space && it.via != via }.forEach { it.send(AccessMembership(signed, state.owner)) }
        }
        // Who no longer works on it through this access: told (above), then given nothing more (not the commits below).
        val latest = access.stateOf(documentId, via)?.members?.takeIf { it.version > membership.version } ?: membership
        for (link in ofAccess) {
            val device = link.peerHello?.device ?: continue
            if (link.authorized && (latest.memberOf(device) == null || latest.ended)) closeSoon(link)
        }
        // The addresses of the devices no longer members of any document go
        scope.launch { saveAddresses() }
        if (membership.ended || membership.memberOf(device) == null) {
            // This device was removed, or the sharing ended: it keeps its copy
            if (access === sharing) {
                sharing.forget(documentId, via)
            } else {
                // A shared folder: its documents too (their other accesses kept), each device keeping its copies
                val inSpace = sharing.through(documentId).keys
                spaceSharing?.forget(documentId)
                inSpace.forEach { id -> linksOf(id).filter { it.via == documentId }.forEach { closeSoon(it) } }
            }
            ofAccess.forEach { closeSoon(it) }
            return
        }
        // Send missing MLS commits to active members (never to closing or removed links)
        val activeTargets = targets.filter { target ->
            val targetDevice = target.peerHello?.device ?: return@filter false
            !target.closing && !latest.ended && latest.memberOf(targetDevice) != null
        }
        for (target in activeTargets) {
            val startEpoch = if (target.peerEpoch > 0) target.peerEpoch else state.epoch - 1
            for ((fromEpoch, saved) in MembershipCoordinator.commitsFrom(state, startEpoch)) {
                val commitBytes = decodeBase64Url(saved.commit) ?: continue
                target.send(MlsCommit(fromEpoch, commitBytes, saved.membership))
                if (fromEpoch + 1 > target.peerEpoch) target.peerEpoch = fromEpoch + 1
            }
        }
        // A shared folder: its documents follow it, their connections told
        if (access !== sharing) followSpace(documentId)
        // A document's own sharing naming other folders: their libraries may take it in now
        if (access === sharing && via == null) spaces?.reconcile()
    }

    /**
     * The documents of the space [spaceId] take its sharing again (its membership or its keys
     * changed, or what it holds): their connections through it are told the membership, and the
     * devices no longer members disconnected from them.
     */
    private suspend fun followSpace(spaceId: String) {
        val spaceSharing = spaceSharing ?: return
        val before = sharing.through(spaceId)
        spaceSharing.follow(spaceId)
        val after = sharing.through(spaceId)
        for ((documentId, state) in after) {
            if (before[documentId]?.membership?.bytes?.contentEquals(state.membership?.bytes) == true) continue
            onMembershipChanged(documentId, state, from = null)
        }
        // Out of the space: reached through it no more (its own sharing, if any, goes on)
        for (documentId in before.keys - after.keys) {
            linksOf(documentId).filter { it.via == spaceId }.forEach { closeSoon(it) }
            leftSpace(documentId, spaceId)
        }
        for (documentId in after.keys) nameSpaces(documentId)
    }

    /**
     * The document [documentId] shared on its own by this device and in shared folders: each folder
     * names its own sharing ([ShareItem], when this device may), and its own sharing names each
     * folder ([SpaceRef]), so that the members of each access take the membership of the other
     * (see `docs/plans/shared-access.md`).
     */
    private suspend fun nameSpaces(documentId: String) {
        val spaceSharing = spaceSharing ?: return
        val library = spaces ?: return
        val own = sharing.stateOf(documentId, null) ?: return
        if (own.members == null || own.members?.ended == true) return
        if (own.owner != device) {
            // Owned by another device, brought in with its consent: the folder names its sharing
            val membership = sharing.membershipOf(documentId, null) ?: return
            for (state in sharing.accessOf(documentId)?.spaces.orEmpty()) {
                val space = state.space ?: continue
                val consented = membership.spaces.any { it.space == space && it.writesUpTo == null } || own.placement?.ref?.space == space
                if (consented && spaceSharing.mayShareItem(space)) library.shareItem(space, documentId, documentId, own.owner)
            }
            return
        }
        for (state in sharing.accessOf(documentId)?.spaces.orEmpty()) {
            val space = state.space ?: continue
            val spaceOwner = spaceSharing.spaces.stateOf(space)?.owner ?: continue
            if (spaceSharing.mayShareItem(space)) library.shareItem(space, documentId, documentId, device)
            val named = sharing.membershipOf(documentId, null)?.spaces?.firstOrNull { it.space == space }
            if (named?.owner == spaceOwner && named.writesUpTo == null) continue
            sharing.nameSpace(documentId, SpaceRef(space, spaceOwner))?.let { onMembershipChanged(documentId, it, from = null) }
        }
    }

    /**
     * The document [documentId] shared on its own by this device left the shared folder [spaceId]:
     * its own sharing says up to where the folder's members wrote it ([SpaceRef.writesUpTo]), the
     * devices of its own sharing taking nothing of theirs after.
     */
    private suspend fun leftSpace(documentId: String, spaceId: String) {
        val own = sharing.stateOf(documentId, null) ?: return
        if (own.owner != device || own.members == null) return
        val named = sharing.membershipOf(documentId, null)?.spaces?.firstOrNull { it.space == spaceId } ?: return
        if (named.writesUpTo != null) return
        val members = spaceSharing?.spaces?.membershipOf(spaceId)?.let { it.members + it.removed }.orEmpty()
        val writesUpTo = buildMap {
            for (member in members) {
                val derived = Replica.of(member.device)
                put(derived, maxOf(this[derived] ?: 0L, lastSequenceOf(documentId, derived)))
                if (member.replica.isNotEmpty() && !Replica.isDerived(member.replica)) {
                    put(member.replica, maxOf(this[member.replica] ?: 0L, lastSequenceOf(documentId, member.replica)))
                }
            }
        }
        sharing.nameSpace(documentId, named.copy(writesUpTo = writesUpTo))?.let { onMembershipChanged(documentId, it, from = null) }
    }

    /** Gives [link] the memberships of the other accesses of its document (see [AccessMembership]), the ones learned too. */
    private suspend fun sendOtherMemberships(link: Link) {
        if (link.space) return
        val access = sharing.accessOf(link.documentId) ?: return
        for (state in access.all + access.learned) {
            if (!state.learned && state.space == link.via) continue
            val signed = state.membership ?: continue
            // The placement this device made, to the folder it names
            val placement = state.placement?.takeIf { state.learned || it.ref.space == link.via }
            link.send(AccessMembership(signed, state.owner, placement))
        }
    }

    /**
     * The membership of another access of the document of [link]: learned when this device is not
     * in that access and it is anchored ([isAnchored]); given on to the other connections of the
     * document, and the operations waiting for it taken again. One not signed by the owner it names
     * closes the connection; one not anchored (yet) is left.
     */
    private suspend fun onAccessMembership(link: Link, message: AccessMembership) {
        if (link.space) return
        val documentId = link.documentId
        val membership = message.membership.open(message.owner) ?: throw SyncException("A membership not signed by its owner")
        val via = when {
            membership.kind == MembershipKind.DOCUMENT && membership.documentId == documentId -> null
            membership.kind == MembershipKind.SPACE -> membership.documentId
            else -> throw SyncException("The membership of another document")
        }
        val access = sharing.accessOf(documentId) ?: return
        // An access of this device: its membership comes on its own connections
        if (access.of(via) != null) return
        if (!isAnchored(documentId, via, membership, message.owner, message.placement)) return
        if (!sharing.learn(documentId, via, message.owner, message.membership, message.placement)) return
        linksOf(documentId).filter { it !== link && it.authorized && !it.space }.forEach { it.send(message) }
        val deferred = link.deferred.toList()
        link.deferred.clear()
        if (deferred.isNotEmpty()) onOperations(link, deferred) else link.recountWaiting()
    }

    /**
     * Whether [membership] (signed by [owner]) of the access of [documentId] through [via] is
     * anchored in what this device trusts already (see `docs/plans/shared-access.md`):
     *
     * * the document's own sharing ([via] `null`), for a member of a shared folder it is in: that
     *   folder names it in its catalog as owned by [owner] ([ShareItem]), and it names the folder
     *   (its [Membership.spaces], or a [placement] by a member it granted);
     * * a shared folder, for a member of the document's own sharing: that sharing names the folder
     *   and [owner] as its owner (or a [placement] does, by a member it granted).
     */
    internal suspend fun isAnchored(documentId: String, via: String?, membership: Membership, owner: String, placement: Placement?): Boolean {
        val access = sharing.accessOf(documentId) ?: return false
        if (via == null) {
            if (membership.kind != MembershipKind.DOCUMENT || membership.documentId != documentId) return false
            val library = spaces ?: return false
            return access.spaces.any { state ->
                val space = state.space ?: return@any false
                val entry = library.view(space).firstOrNull { it.id == documentId } ?: return@any false
                entry.sharedAs == SharedAs(documentId, owner) &&
                    (membership.spaces.any { it.space == space } || placement != null && placement.ref.space == space && placement.isAllowedBy(membership))
            }
        }
        if (membership.kind != MembershipKind.SPACE || membership.documentId != via) return false
        val own = sharing.membershipOf(documentId, null) ?: sharing.learnedOf(documentId, null)
        if (own != null && (own.spaces.any { it.space == via && it.owner == owner } ||
                placement != null && placement.ref.space == via && placement.ref.owner == owner && placement.isAllowedBy(own))
        ) return true
        // A folder around or inside one the document is reached through here (see docs/plans/shared-access.md)
        val spaces = spaceSharing?.spaces ?: return false
        val library = this.spaces ?: return false
        for (state in access.spaces) {
            val space = state.space ?: continue
            // Around it: the folder of this device names it, with its owner
            if (spaces.membershipOf(space)?.spaces?.any { it.space == via && it.owner == owner } == true) return true
            // Inside it: the folder of this device names the root of the other as shared by its owner,
            // above the document, and the other names it
            if (membership.spaces.none { it.space == space }) continue
            val view = library.view(space).associateBy { it.id }
            var current = view[documentId]?.parent
            var steps = 0
            while (current != null && steps++ <= view.size) {
                val folder = view[current] ?: break
                if (folder.sharedAs == SharedAs(via, owner)) return true
                current = folder.parent
            }
        }
        return false
    }

    /** What the memberships of every access of [documentId] allow together (for the tests). */
    internal suspend fun unionOf(documentId: String): UnionMembership? = sharing.unionOf(documentId)

    /** Closes [link] once the messages queued on it are sent, nothing more queued meanwhile (see [Link.closing]). */
    private fun closeSoon(link: Link) {
        link.closing = true
        scope.launch {
            delay(CLOSE_DELAY_MS)
            link.channel.close()
        }
    }

    private suspend fun onMlsCommit(link: Link, message: MlsCommit) {
        if (!link.authorized && !link.waitingMembership) return
        if (link.via != null) return
        val outcome = link.access.applyMlsCommit(link.documentId, link.via, message.fromEpoch, message.commit, message.membership)
        when (outcome) {
            is CommitOutcome.Advanced -> {
                diagnostics.onMlsCommit(link.documentId, message.fromEpoch, "advanced")
                if (message.fromEpoch + 1 > link.peerEpoch) link.peerEpoch = message.fromEpoch + 1
                onMembershipChanged(link.documentId, outcome.state, from = link, access = link.access)
                if (link.space) followSpace(link.documentId)
                resumeAfterMembershipUpdate(link)
            }
            is CommitOutcome.Removed -> {
                diagnostics.onMlsCommit(link.documentId, message.fromEpoch, "removed")
                onMembershipChanged(link.documentId, outcome.state, from = link, access = link.access)
            }
            CommitOutcome.DuplicateOrStale -> {
                diagnostics.onMlsCommit(link.documentId, message.fromEpoch, "duplicate_or_stale")
            }
            CommitOutcome.Rejected -> {
                diagnostics.onMlsCommit(link.documentId, message.fromEpoch, "rejected")
                throw SyncException("Rejected MLS commit")
            }
        }
    }

    /** A member leaves: the owner removes it. */
    private suspend fun onLeave(link: Link) {
        val hello = link.peerHello ?: return
        // Its own sharing (or a shared folder's own): the access of a folder is the folder's to change
        if (link.via == null && link.access.stateOf(link.documentId, null)?.owner == device) removeMember(link.documentId, hello.device)
    }

    // ==========================================================
    // Addresses
    // ==========================================================

    /**
     * Signs where this device can be reached on [transport] now ([address]; `null`: no longer) and
     * gives it to the members connected, who relay it to the others.
     */
    public suspend fun publishAddress(transport: String, address: String?) {
        var signed: DeviceAddress? = null
        own.update { addresses ->
            val previous = addresses[transport]
            if (address == null) return@update addresses - transport
            if (previous?.address == address) return@update addresses
            // Always more recent than the one before, even within the same millisecond
            val issuedAt = maxOf(currentTimeMillis(), (previous?.issuedAt ?: 0) + 1)
            addresses + (transport to DeviceAddress.sign(identity, transport, address, issuedAt).also { signed = it })
        }
        val message = DeviceAddresses(listOf(signed ?: return))
        connections.filter { it.authorized }.forEach { it.trySend(message) }
    }

    /** The addresses kept, of the members still. */
    private suspend fun loadAddresses() {
        try {
            val members = memberDevices()
            known.take(addressBook.load(), device) { it in members }
        } finally {
            addressesLoaded.complete(Unit)
        }
    }

    /** The members of the documents shared now. */
    private suspend fun memberDevices(): Set<String> {
        // The memberships checked once each (see DocumentSharing.memberships), not their signatures again
        return (sharing.allMemberships() + spaceSharing?.spaces?.allMemberships().orEmpty())
            .filter { !it.ended }
            .flatMapTo(mutableSetOf()) { membership -> membership.members.map { it.device } }
    }

    /** Keeps the addresses known, of the members only. */
    private suspend fun saveAddresses() {
        addressesLoaded.await()
        addressesMutex.withLock {
            val members = memberDevices()
            known.retain { it in members }
            addressBook.save(known.list())
        }
    }

    /**
     * The device of [link] works on the document with this one: its addresses (from its [hello]),
     * and to it the ones of the other members this device knows.
     */
    private suspend fun exchangeAddresses(link: Link, hello: Hello) {
        val membership = link.access.membershipOf(link.documentId, link.via) ?: return
        onAddresses(link, hello.addresses.filter { it.device == hello.device }, membership)
        addressesLoaded.await()
        val others = known.of(membership.members.map { it.device }.filter { it != hello.device && it != device })
        if (others.isNotEmpty()) link.send(DeviceAddresses(others))
    }

    private suspend fun onDeviceAddresses(link: Link, addresses: List<DeviceAddress>) {
        val membership = link.access.membershipOf(link.documentId, link.via) ?: return
        onAddresses(link, addresses, membership)
    }

    /**
     * Keeps the addresses of [addresses] of members of the document of [from] (see
     * [KnownAddresses.take]), and relays the ones kept to the other members connected (never back).
     */
    private suspend fun onAddresses(from: Link, addresses: List<DeviceAddress>, membership: Membership) {
        if (addresses.isEmpty()) return
        addressesLoaded.await()
        val taken = known.take(addresses, device) { !membership.ended && membership.memberOf(it) != null }
        if (taken.isEmpty()) return
        scope.launch { saveAddresses() }
        for (link in connections.filter { it !== from && it.authorized }) {
            val members = link.access.membershipOf(link.documentId, link.via) ?: continue
            val relayed = taken.filter { it.device != link.peerHello?.device && members.memberOf(it.device) != null }
            if (relayed.isNotEmpty()) link.trySend(DeviceAddresses(relayed))
        }
    }

    // ==========================================================
    // Joining
    // ==========================================================

    /** A device joins with the invitation [grant] of this device, the owner: admitted, once approved if needed. */
    private suspend fun onJoinRequest(link: Link, grant: InvitationGrant, hello: Hello) {
        val state = link.access.stateOf(link.documentId, link.via) ?: return link.channel.close()
        if (state.members?.memberOf(hello.device) != null && connections.firstOrNull {
                it !== link && it.documentId == link.documentId && it.access === link.access &&
                    it.via == link.via && it.authorized && !it.closed && it.peerDevice == hello.device
            } != null
        ) {
            link.channel.close()
            return
        }
        val keyPackage = hello.keyPackage
        if (keyPackage.isEmpty()) {
            diagnostics.onFrameRejected(link.documentId, "join hello missing keyPackage")
            link.channel.close()
            return
        }
        if (!grant.approval) {
            link.access.admit(link.documentId, hello.device, hello.name, grant.role, keyPackage)?.let { outcome ->
                onMembershipChanged(link.documentId, outcome.state, from = link, access = link.access)
                admit(link, outcome, hello)
            }
            return
        }
        // Waits for the owner as long as the device stays connected, without stopping the connection
        val request = JoinRequest(link.documentId, hello.device, hello.name, grant.role)
        link.request = request
        requests.update { it + request }
        scope.launch {
            val approved = request.decision.await()
            requests.update { it - request }
            if (!approved) {
                link.send(JoinRefused)
                closeSoon(link)
                return@launch
            }
            link.access.admit(link.documentId, hello.device, hello.name, grant.role, keyPackage)?.let { outcome ->
                onMembershipChanged(link.documentId, outcome.state, from = link, access = link.access)
                admit(link, outcome, hello)
            }
        }
    }

    /** Gives the device of [link] the MLS Welcome and signed membership, then works with it. */
    private suspend fun admit(link: Link, outcome: AdmitOutcome, hello: Hello) {
        val state = link.access.stateOf(link.documentId, link.via) ?: outcome.state
        val signed = state.membership ?: return
        link.send(MlsWelcome(outcome.welcome, signed))
        diagnostics.onMlsWelcome(link.documentId, state.epoch, issued = true)
        link.peerEpoch = state.epoch
        link.authorized = true
        workWith(link, hello)
    }

    /** The owner admitted this device via MLS Welcome: the document follows. */
    private suspend fun onMlsWelcome(link: Link, message: MlsWelcome) {
        if (link.match !is TagMatch.Joining || link.authorized) return
        val owner = link.peerHello?.device ?: return
        val membership = link.access.admittedFromWelcome(link.documentId, owner, message.welcome, message.membership)
            ?: return link.channel.close()
        diagnostics.onMlsWelcome(link.documentId, membership.epoch, issued = false)
        // A shared folder: kept in the library where the user chose
        if (link.space) {
            val readOnly = !MembershipCoordinator.allows(membership.memberOf(device)?.role, Permission.WRITE_OPERATIONS)
            joinLibrary(link.documentId, (link.match as TagMatch.Joining).invitation, readOnly)
        }
        joinStates.update { it + (link.documentId to JoinStatus.ADMITTED) }
        link.authorized = true
        workWith(link, link.peerHello ?: return)
    }

    private suspend fun onRefused(link: Link) {
        if (link.match !is TagMatch.Joining) return
        link.access.forget(link.documentId, link.via)
        joinStates.update { it + (link.documentId to JoinStatus.REFUSED) }
        link.channel.close()
    }

    /** The joining of the document of [link] waits for the owner to admit this device (or to approve it first). */
    private fun waitingApproval(link: Link) {
        if (link.match is TagMatch.Joining && !link.authorized && link.peerHello != null) {
            joinStates.update { it + (link.documentId to JoinStatus.WAITING_APPROVAL) }
        }
    }

    /**
     * Whether [giver] may give the document [documentId] to a device without it: its owner, or, in
     * a shared folder, the device that brought it into the folder (see [SpaceSharing.mayGive]).
     */
    private suspend fun mayGive(documentId: String, giver: String): Boolean = intake.mayGive(documentId, giver)

    /**
     * Whether the document [documentId] of a shared folder is taken from its owner rather than from
     * [giver] (see `docs/plans/brought-by.md`): the owner is connected about the folder and its heads
     * name the document. The owner gives it then, on its own connection about the document; another
     * device is believed only while the owner cannot give it, and its connection is closed.
     */
    private suspend fun ownerGivesInstead(documentId: String, giver: String): Boolean {
        val access = sharing.accessOf(documentId) ?: return false
        if (access.own?.owner == giver) return false
        val spaces = spaceSharing?.spaces ?: return false
        val owners = access.spaces.mapNotNull { state -> state.space?.let { space -> spaces.stateOf(space)?.owner?.let { space to it } } }
        if (owners.any { it.second == giver }) return false
        val activeSpaceLinks = connections.filter { it.space && it.authorized && !it.closed }
        return mutex.withLock {
            owners.any { (space, owner) ->
                remoteHeads[space]?.get(owner)?.containsKey(documentId) == true &&
                    activeSpaceLinks.any { it.documentId == space && it.peerHello?.device == owner }
            }
        }
    }

    /** The shared folder [spaceId] admitted this device: kept in the library where the user chose to put it. */
    private suspend fun joinLibrary(spaceId: String, invitation: Invitation, readOnly: Boolean) = spaceJoins.withLock {
        val library = spaces ?: return@withLock
        // Admitted again over another connection (both devices reaching each other): kept already
        if (library.has(spaceId)) return@withLock
        val root = mutex.withLock { spaceRoots.remove(spaceId) } ?: SpaceRoot.NewFolder
        val rootFolder = when (root) {
            SpaceRoot.Library -> null
            is SpaceRoot.Folder -> root.folderId
            SpaceRoot.NewFolder -> library.newRootFolder(invitation.title)
            SpaceRoot.InPlace -> library.namedRootOf(spaceId) ?: library.newRootFolder(invitation.title)
        }
        library.join(spaceId, rootFolder, readOnly)
        // The sharing waiting for the space, kept with it now that it is in the library
        spaceSharing?.spaces?.saveAgain(spaceId)
    }

    /** Sends the other device of [link], about a shared folder, the changes of its catalog it misses; then the ones made as they are made. */
    private suspend fun catchUpSpace(link: Link, hello: Hello) {
        val library = spaces ?: return
        // Joining: the catalog comes from the other device
        if (!library.has(link.documentId)) return
        link.catalogLock.withLock {
            if (hello.hasDocument) link.catalogSent.putAll(hello.versionVector)
            library.operationsAfter(link.documentId, link.catalogSent).chunked(MAX_BATCH).forEach { sendCatalog(link, it) }
            link.catalogCaughtUp = true
        }
        // What each document is at here: the other device connects about the ones that differ
        link.send(DocumentHeads(headsOf(link.documentId)))
    }

    /**
     * The heads of the documents of [spaceId] this device has: a hash of the version vector of each
     * one and of the versions of its items (the lectures...), the same on two devices with the same
     * document.
     */
    private suspend fun headsOf(spaceId: String): Map<String, String> {
        val library = spaces ?: return emptyMap()
        val store = documents.store
        val here = store.documents.first().mapTo(HashSet()) { it.id } + store.trash.first().flatMap { it.documentIds }
        val ids = library.view(spaceId).filter { it.kind == CatalogItemKind.DOCUMENT && it.id in here }.map { it.id }
        // The vectors of all of them at once: a library has many documents (docs/plans/ios-stability.md)
        val vectors = store.versionVectors(ids)
        return ids.associateWith { id ->
            val vector = vectors[id].orEmpty().entries.sortedBy { it.key }.joinToString(",") { "${it.key}:${it.value}" }
            val items = attachments?.versions(id).orEmpty().entries.sortedBy { it.key }.joinToString(",") { "${it.key}=${it.value}" }
            Sha256.of("$vector|$items".encodeToByteArray())
        }
    }

    /** Tells the members connected about each space the heads of its documents, when they changed. */
    private suspend fun tellHeads() {
        val library = spaces ?: return
        val all = HashMap<String, Map<String, String>>()
        for (space in library.spaces()) {
            val heads = headsOf(space.id)
            all[space.id] = heads
            val changed = mutex.withLock { (ownHeads[space.id] != heads).also { ownHeads[space.id] = heads } }
            if (changed) linksOf(space.id).filter { it.space && it.authorized && it.catalogCaughtUp }.forEach { it.trySend(DocumentHeads(heads)) }
        }
        // With the heads just computed, not computed again
        recomputeWanted(all)
    }

    /** The heads of the documents of the space of [link], as its other device has them. */
    private suspend fun onDocumentHeads(link: Link, heads: Map<String, String>) {
        if (!link.space) return
        val device = link.peerHello?.device ?: return
        if (heads.size > MAX_HEADS) throw SyncException("Too many heads")
        mutex.withLock { remoteHeads.getOrPut(link.documentId) { mutableMapOf() }[device] = heads }
        recomputeWanted()
    }

    /** This device works on [documentId]: wanted for a while (the others see its presence). */
    private suspend fun markWorkedOn(documentId: String) {
        if (spaceSharing == null) return
        val (first, count) = mutex.withLock {
            val count = ++presenceCount
            (workedOn.put(documentId, count) == null) to count
        }
        if (!first) return
        recomputeWanted()
        // No longer wanted once it is left alone for a while (no presence for a whole wait): one
        // job per document, not one per presence (they come many times a second)
        scope.launch {
            var seen = count
            while (true) {
                delay(WORKED_ON_MS)
                val left = mutex.withLock {
                    val last = workedOn[documentId]
                    if (last == null || last == seen) {
                        workedOn.remove(documentId)
                        true
                    } else {
                        seen = last
                        false
                    }
                }
                if (left) break
            }
            recomputeWanted()
        }
    }

    /**
     * The documents of the spaces to connect about (see [wantedDocuments]): the ones whose heads
     * differ from the ones of a member connected about their space (or that one of the two has
     * not), the ones worked on here lately; the others tell the transports when it changes.
     */
    private suspend fun recomputeWanted(computed: Map<String, Map<String, String>> = emptyMap()) {
        val library = spaces ?: return
        val wanted = HashSet<String>()
        for (space in library.spaces()) {
            val mine = computed[space.id] ?: headsOf(space.id)
            val connected = connections.filter { it.space && it.authorized && it.documentId == space.id }
                .mapNotNullTo(HashSet()) { it.peerHello?.device }
            val peers = mutex.withLock { remoteHeads[space.id].orEmpty().filterKeys { it in connected } }
            val inSpace = library.view(space.id).filter { it.kind == CatalogItemKind.DOCUMENT }.map { it.id }
            for (heads in peers.values) {
                for (documentId in inSpace) {
                    val theirs = heads[documentId]
                    val ours = mine[documentId]
                    if ((theirs != null || ours != null) && theirs != ours) wanted += documentId
                }
            }
        }
        mutex.withLock { wanted += workedOn.keys }
        val inSpaces = sharing.allAccesses().filterValues { it.spaces.isNotEmpty() }.keys
        wanted.retainAll(inSpaces)
        val before = wantedDocuments.value
        if (wanted == before) return
        wantedDocuments.value = wanted
        // The transports connect about the documents wanted now
        (wanted - before).forEach { changedFlow.tryEmit(it) }
        // The connections of the ones no longer wanted close once idle
        for (documentId in before - wanted) linksOf(documentId).forEach { scheduleIdleClose(it) }
    }

    /**
     * Closes the connection [link] about a document of a shared folder once it has been idle (no
     * message but [Ping]) for [IDLE_CLOSE_MS] and its document is not wanted (see
     * [wantedDocuments]); its next changes open another one.
     */
    private fun scheduleIdleClose(link: Link) {
        if (link.idleCheck?.isActive == true) return
        link.idleCheck = scope.launch {
            while (true) {
                val seen = link.activity
                delay(IDLE_CLOSE_MS)
                if (link.closed) return@launch
                if (sharing.stateOf(link.documentId, link.via) == null) return@launch
                if (link.via == null || link.documentId in wantedDocuments.value) return@launch
                // Nothing but pings came meanwhile: idle
                if (link.activity == seen) {
                    link.channel.close()
                    return@launch
                }
            }
        }
    }

    /** A change of the catalog of [spaceId] made here: to the members connected about the folder. */
    private suspend fun onLocalCatalogOperation(spaceId: String, operation: CatalogOperation) {
        // A document added or taken out: shared through the space or not
        followSpace(spaceId)
        catalogChanged.tryEmit(Unit)
        for (link in linksOf(spaceId).filter { it.space && it.authorized }) {
            link.catalogLock.withLock { if (link.catalogCaughtUp) sendCatalog(link, listOf(operation)) }
        }
    }

    /**
     * [operations] of the catalog of the space of [link] sealed for it with the proofs of their
     * authors (this device signs its own, the ones of the others go as they came), the ones the
     * other device has not got only.
     */
    private suspend fun sendCatalog(link: Link, operations: List<CatalogOperation>) {
        val library = spaces ?: return
        val spaceId = link.documentId
        val missing = operations.filter { operation ->
            val id = operation.id
            (id.sequence > (link.catalogSent[id.replica] ?: 0L)).also { if (it) link.catalogSent[id.replica] = id.sequence }
        }
        if (missing.isEmpty()) return
        val mine = replica()
        val former = documents.store.formerReplicaIds()
        val membership = link.access.membershipOf(spaceId)
        val ownFormer = former.filterTo(HashSet()) { membership?.deviceOf(it) == device }
        val own = ownFormer + mine
        val unnamedFormer = former - ownFormer
        val proofs = library.proofs(spaceId, missing.filter { it.id.replica !in own && it.id.replica !in unnamedFormer }.map { it.id })
        val sealed = missing.mapNotNull { operation ->
            val id = operation.id
            val proof = when (id.replica) {
                in unnamedFormer -> return@mapNotNull null
                in own -> OperationProof.signCatalog(identity, spaceId, id.replica, id.sequence, SyncCodec.encodeCatalogOperation(operation))
                else -> proofs[id]?.let(OperationProof::decode)
            }
            proof?.let { link.seal.seal(id.replica, id.sequence, it) }
        }
        if (sealed.isNotEmpty()) link.send(CatalogOperations(sealed))
    }

    /** Changes of the catalog of the space of [link], opened with its key: the same as their identities in clear. */
    private suspend fun onCatalogOperations(link: Link, sealed: List<SealedOperation>) {
        if (!link.space || spaces?.has(link.documentId) != true) return
        for (item in sealed) {
            val proof = link.seal.open(item)
            val operation = SyncCodec.decodeCatalogOperation(proof.content)
            if (operation.id.replica != item.replica || operation.id.sequence != item.sequence) {
                throw SyncException("A change of a folder sealed under another identity")
            }
            link.catalogPending += operation to proof
        }
        if (link.catalogPending.size > MAX_PENDING_CATALOG) throw SyncException("Too many changes of a folder waiting")
        applyCatalog(link)
    }

    /**
     * Applies the changes of the catalog of [link] that follow the ones applied (of the members
     * known: the others wait for the membership), checked first: signed by the device of their
     * replica as its role allows, and admitted by the catalog (stamps, bounds). One that is not
     * closes the connection, before anything of the batch is applied.
     */
    private suspend fun applyCatalog(link: Link) {
        if (spaces == null || spaceSharing == null) return
        val spaceId = link.documentId
        val membership = link.access.membershipOf(spaceId) ?: return
        val operations = intake.takeCatalog(spaceId, membership, link.catalogPending) { link.closingReason = ClosingReason.CLOCK_AHEAD }
        link.recountWaiting()
        if (operations.isEmpty()) return
        followSpace(spaceId)
        catalogChanged.tryEmit(Unit)
        // To the other members connected about the folder (never back)
        for (other in linksOf(spaceId).filter { it !== link && it.space && it.authorized }) {
            other.catalogLock.withLock { if (other.catalogCaughtUp) sendCatalog(other, operations) }
        }
    }

    // ==========================================================
    // Operations
    // ==========================================================

    private suspend fun onSnapshot(link: Link, snapshot: DocumentSnapshot, base: Map<String, Long>) {
        if (link.sync != null || snapshot.id != link.documentId) return
        // From its owner only (a member could give anything), or, in a shared folder, from the device that brought it
        val giver = link.peerHello?.device ?: return
        if (!mayGive(link.documentId, giver)) return
        // Closed rather than kept without the document: its operations would be dropped
        if (ownerGivesInstead(link.documentId, giver)) return link.channel.close()
        val sync = adopt(snapshot, base)
        link.sync = sync
        // The connections with members made before it came carry none of its operations (the other
        // device was told this one has none): closed, so that they are made again with it
        val without = connections.filter { it !== link && it.documentId == link.documentId && !it.space && it.sync == null && it.match is TagMatch.Member }
        without.forEach { it.channel.close() }
        // Kept with the document now that it is here
        sharing.saveAgain(link.documentId)
        // The owners of its folders, having it now, confirm who gives it
        sharing.accessOf(link.documentId)?.spaces?.forEach { state -> state.space?.let { spaceSharing?.confirmGivers(it) } }
        link.peerHello?.let { catchUp(link, sync, it) }
    }

    /**
     * Sends the other device what it misses: the document if it does not have it, the operations
     * it has not applied; then the operations as they are made.
     */
    private suspend fun catchUp(link: Link, sync: DocumentSync, hello: Hello) {
        // A device without the document gets it from its owner (see onSnapshot)
        if (!hello.hasDocument && !mayGive(link.documentId, device)) return
        // From now on the operations applied here wait for the link
        sync.open.edit { sync.links.add(link) }
        val known = if (hello.hasDocument) {
            hello.versionVector
        } else {
            // With the operations no longer in the log (in the snapshot): the others follow
            val base = sync.open.compactedOperations()
            link.send(Snapshot(sync.open.edit { it.document.snapshot() }, base))
            base
        }
        sync.open.operationsAfter(known).chunked(MAX_BATCH).forEach { link.sendOperationsBatch(it) }
        sync.open.edit {
            link.caughtUp = true
            for (operation in link.waiting) link.sendOperations(listOf(operation))
            link.waiting.clear()
        }
        requestResources(link, sync)
        // What this device has, for the compaction of the log (each device says its own); said again
        // as it changes (see tellVersions)
        val vector = sync.open.edit { session -> session.versionVector.also { link.toldVersions = it } }
        link.send(KnownVersions(mapOf(device to vector)))
        // Then the items beside the document
        val canSignNew = MembershipCoordinator.allows(sharing.unionOf(link.documentId)?.roleOf(device), Permission.WRITE_OPERATIONS)
        attachments?.let { link.send(AttachmentVersions(itemSignatures.signedAll(it, link.documentId, canSignNew = canSignNew))) }
    }

    /**
     * [operations] sealed for [link] with the proofs of their authors: this device signs its own,
     * the ones of the others go as they came (an operation of another device without one is left
     * to its author).
     */
    private suspend fun seal(link: Link, operations: List<Operation>): List<SealedOperation> {
        val sync = link.sync ?: return emptyList()
        val mine = replica()
        val former = documents.store.formerReplicaIds()
        val union = sharing.unionOf(link.documentId)
        val ownFormer = former.filterTo(HashSet()) { union?.deviceOf(it) == device }
        val own = ownFormer + mine
        val unnamedFormer = former - ownFormer
        val proofs = sync.proofsOf(operations.filter { it.id.replica !in own && it.id.replica !in unnamedFormer }.map { it.id })
        return operations.mapNotNull { operation ->
            val id = operation.id
            val proof = when (id.replica) {
                in unnamedFormer -> return@mapNotNull null
                in own -> sync.ownProof(operation)
                else -> proofs[id]
            }
            proof?.let { link.seal.seal(id.replica, id.sequence, it) }
        }
    }

    /** The operation of [sealed], opened with the key of [link]: the same as its identity in clear. */
    private fun open(link: Link, sealed: SealedOperation): Received {
        val proof = link.seal.open(sealed)
        val operation = SyncCodec.decodeOperation(proof.content)
        if (operation.id.replica != sealed.replica || operation.id.sequence != sealed.sequence) {
            throw SyncException("An operation sealed under another identity")
        }
        return Received(operation, proof)
    }

    private suspend fun onOperations(link: Link, operations: List<Received>) {
        val sync = link.sync ?: return
        val sorted = intake.sort(link.documentId, operations) ?: return link.recountWaiting()
        // Of a device this one does not know yet (admitted meanwhile), or that the accesses name for
        // different devices: kept on the connection until the membership comes
        if (sorted.waiting.isNotEmpty()) {
            link.deferred.addAll(sorted.waiting)
            if (link.deferred.size > MAX_DEFERRED) throw SyncException("Too many operations waiting for their membership")
            if (sorted.unknownDevice) {
                link.access.membershipOf(link.documentId, link.via)?.let { link.send(MembershipQuery(it.version)) }
            }
        }
        link.recountWaiting()
        if (link.pending.size + sorted.known.size > MAX_PENDING) {
            diagnostics.onFrameRejected(link.documentId, "pending operations buffer limit exceeded")
            throw SyncException("Too many operations waiting to be applied")
        }
        // The connection carrying one that is refused is closed
        val accepted = intake.take(link.documentId, sorted, sync.open, { sync.remember(it) }) { link.closingReason = ClosingReason.CLOCK_AHEAD }
        if (accepted.isEmpty()) return
        sync.open.edit { session ->
            link.pending.addAll(accepted)
            sync.receivingFrom = link
            try {
                applyPending(session, link.pending)
            } finally {
                sync.receivingFrom = null
            }
        }
        requestResources(link, sync)
    }

    /**
     * Applies the operations of [pending] that follow the ones applied (each replica in order),
     * dropping the ones applied already.
     */
    private fun applyPending(session: DocumentSession, pending: MutableList<Operation>) {
        var progress = true
        while (progress && pending.isNotEmpty()) {
            progress = false
            val iterator = pending.iterator()
            while (iterator.hasNext()) {
                val operation = iterator.next()
                val last = session.lastApplied(operation.id.replica)
                if (operation.id.sequence <= last) {
                    iterator.remove()
                } else if (operation.id.sequence == last + 1) {
                    session.receive(operation)
                    iterator.remove()
                    progress = true
                }
            }
        }
    }

    /**
     * What the other device has: the operations all the members have leave the log. What it says of
     * the others is not taken: they say it themselves (a member could make the others drop what
     * one of them misses).
     */
    private suspend fun onKnownVersions(link: Link, versions: Map<String, Map<String, Long>>) {
        val sender = link.peerHello?.device ?: return
        intake.versionsOf(link.documentId, link.via, sender, versions)
        val sync = link.sync ?: return
        compact(link.documentId, sync)
    }

    /**
     * Removes from the log of [documentId] the operations every member has (known from what they
     * said): the members of every access of it, each one known through some access.
     */
    private suspend fun compact(documentId: String, sync: DocumentSync) {
        val access = sharing.accessOf(documentId) ?: return
        val union = sharing.unionOf(documentId) ?: return
        val mine = sync.open.edit { it.versionVector }
        val said = access.all.fold(emptyMap<String, Map<String, Long>>()) { all, state ->
            (all.keys + state.versions.keys).associateWith { device ->
                val a = all[device].orEmpty()
                val b = state.versions[device].orEmpty()
                (a.keys + b.keys).associateWith { maxOf(a[it] ?: 0L, b[it] ?: 0L) }
            }
        }
        val members = union.members
        val vectors = members.map { member -> if (member.device == device) mine else said[member.device] ?: return }
        val replicas = vectors.flatMap { it.keys }.toSet()
        val base = replicas.associateWith { replica -> vectors.minOf { it[replica] ?: 0L } }.filterValues { it > 0 }
        val done = sync.open.compactedOperations()
        if (base.all { (replica, sequence) -> sequence <= (done[replica] ?: 0L) }) return
        // Every member has all that every other one made (as they said): nothing made without seeing
        // the removals is on its way, what they removed goes for good
        val quiescent = members.zip(vectors).all { (member, vector) ->
            val derivedOk = (base[Replica.of(member.device)] ?: 0L) >= (vector[Replica.of(member.device)] ?: 0L)
            val formerOk = member.replica.isEmpty() || Replica.isDerived(member.replica) ||
                (base[member.replica] ?: 0L) >= (vector[member.replica] ?: 0L)
            derivedOk && formerOk
        }
        sync.open.compact(base, purge = quiescent)
    }

    // ==========================================================
    // Files of the resources
    // ==========================================================

    /** Operations of [sync] taken from a store: its connections ask for the files of their resources. */
    private suspend fun requestResourcesOfLinks(sync: DocumentSync) {
        for (link in sync.open.edit { sync.links.toList() }) requestResources(link, sync)
    }

    /**
     * Asks the other device for the files of the resources this one misses: the ones it has already
     * (the same content, in another document) are not asked for; a download interrupted goes on.
     */
    private suspend fun requestResources(link: Link, sync: DocumentSync) {
        val candidates = sync.open.edit { session ->
            session.document.resources
                .filter { it.type == DocumentResource.ResourceType.PDF || it.type == DocumentResource.ResourceType.IMAGE }
                .map { Triple(it.id, it.hash, it.path) }
        }
        val missing = candidates.filter { (_, _, path) -> path.isEmpty() || !files.exists(path) }
        val asks = mutableListOf<ResourceAsk>()
        for ((id, hash, _) in missing) {
            documents.fileWithContent(hash)?.takeIf { files.exists(it) }?.let { path ->
                sync.open.resourceReceived(id, path)
                continue
            }
            if (!link.requested.add(id)) continue
            asks.add(ResourceAsk(id, downloads.receivedOf(link.documentId, id)))
        }
        if (asks.isNotEmpty()) link.send(ResourceRequest(asks))
    }

    private suspend fun streamResource(link: Link, ask: ResourceAsk) {
        val sync = link.sync ?: return
        val path = sync.open.edit { it.document.findResource(ask.id)?.path }
        val source = path?.let { files.open(it) }
        if (path == null || source == null) {
            link.send(ResourceMissing(ask.id))
            return
        }
        val extension = PlatformFiles.name(path).substringAfterLast('.', "")
        try {
            val total = source.size
            var offset = ask.from.coerceIn(0L, total)
            if (offset > 0L) source.skip(offset)
            if (total == 0L) {
                link.send(ResourceChunk(ask.id, extension, 0L, 0L, ByteArray(0)))
            } else {
                while (offset < total && !link.closed && !link.closing) {
                    val chunk = source.readChunk(minOf(CHUNK_SIZE.toLong(), total - offset).toInt()) ?: break
                    link.send(ResourceChunk(ask.id, extension, offset, total, chunk))
                    offset += chunk.size
                }
            }
        } finally {
            source.close()
        }
    }

    private suspend fun onResourceChunk(link: Link, chunk: ResourceChunk) {
        val sync = link.sync ?: return
        if (chunk.id !in link.requested) return
        val whole = downloads.add(link.documentId, chunk) { sync.open.edit { it.document.findResource(chunk.id)?.hash } } ?: return
        link.requested.remove(chunk.id)
        // Another file than the one its operation names is not kept, and asked for again at the next connection
        sync.open.resourceReceived(chunk.id, whole.path ?: return)
    }

    // ==========================================================
    // Items beside the documents
    // ==========================================================

    /** The items the other device has: the ones wanted here and different are asked for. */
    private suspend fun onAttachmentVersions(link: Link, versions: Map<String, ItemVersion>) {
        if (attachments == null || link.sync == null) return
        // Each one signed by a member that may change the document: the other device checked
        // what it gives on, so one that is not fails the connection
        val union = unionOf(link.documentId)
        for ((key, item) in versions) {
            if (item.size !in 0..MAX_ATTACHMENT_SIZE || !item.isSigned(link.documentId, key)) throw SyncException("An item not signed")
            val member = union?.memberships?.firstNotNullOfOrNull { it.memberOf(item.device) }
            if (!MembershipCoordinator.allows(member?.role, Permission.WRITE_OPERATIONS)) {
                throw SyncException("An item of a device that may not change the document")
            }
        }
        link.attachmentLock.withLock {
            for ((key, item) in versions) {
                // Asked for at another version: maybe not there anymore
                if (link.offered.put(key, item).let { it != null && it.version != item.version }) link.asked.remove(key)
            }
        }
        askForOffered(link)
    }

    /**
     * Asks for the items offered by the other device that are different and wanted here (what is
     * wanted may depend on the items received: asked again after each one), from where an
     * interrupted transfer stopped.
     */
    private suspend fun askForOffered(link: Link) {
        val attachments = attachments ?: return
        val asks = link.attachmentLock.withLock {
            if (link.offered.isEmpty()) return
            val mine = attachments.versions(link.documentId)
            link.offered.entries.removeAll { (key, item) -> mine[key] == item.version }
            val wanted = link.offered.filter { (key, item) ->
                key !in link.asked && attachments.wants(link.documentId, key, item.version) &&
                    attachments.takesFrom(link.documentId, key, item.version, item.device)
            }
            link.asked += wanted.keys
            wanted.map { (key, item) ->
                // From where an interrupted transfer stopped, when the hash of what came is still here
                val received = attachments.received(link.documentId, key, item.version)
                val from = if (received > 0 && partialHashOf(link.documentId, key, item, received) == null) 0L else received
                AttachmentAsk(key, item.version, from)
            }
        }
        if (asks.isNotEmpty()) link.send(AttachmentRequest(asks))
    }

    /** Sends the item asked for by [ask], in parts (from where the other device has it, at the same version). */
    private suspend fun sendAttachment(link: Link, ask: AttachmentAsk) {
        val source = attachments?.open(link.documentId, ask.key) ?: return
        try {
            var offset = if (source.version == ask.version) ask.from.coerceIn(0, source.size) else 0L
            do {
                val bytes = source.read(offset, min(CHUNK_SIZE.toLong(), source.size - offset).toInt()) ?: return
                link.attachmentParts.acquire()
                link.send(AttachmentPart(ask.key, source.version, offset, source.size, bytes))
                offset += bytes.size
            } while (offset < source.size && bytes.isNotEmpty())
        } finally {
            withContext(NonCancellable) { source.close() }
        }
    }

    private suspend fun onAttachmentPart(link: Link, part: AttachmentPart) {
        val attachments = attachments ?: return
        if (link.sync == null || part.size !in 0..MAX_ATTACHMENT_SIZE) return
        var receiving = link.receiving[part.key]
        if (part.offset == 0L || receiving == null) {
            // Only a version offered, signed, and of its size
            val item = link.attachmentLock.withLock { link.offered[part.key] }?.takeIf { it.version == part.version && it.size == part.size } ?: return
            // From the start, or from where an interrupted transfer stopped (with the hash of what came)
            val hash = if (part.offset == 0L) Sha256() else {
                if (part.offset != attachments.received(link.documentId, part.key, part.version)) return
                partialHashOf(link.documentId, part.key, item, part.offset, take = true) ?: return
            }
            link.receiving.remove(part.key)?.receiver?.cancel()
            val receiver = attachments.receive(link.documentId, part.key, part.version, part.size, part.offset)
            if (receiver == null) {
                // Not kept here: not asked for again until it changes
                link.attachmentLock.withLock {
                    link.asked.remove(part.key)
                    link.offered.remove(part.key)
                }
                return
            }
            receiving = Receiving(receiver, item, hash).also { it.received = part.offset }
            link.receiving[part.key] = receiving
        }
        if (part.version != receiving.version || part.offset != receiving.received || receiving.received + part.bytes.size > receiving.size) {
            // Not the next part: the item is asked for again
            link.receiving.remove(part.key)
            link.attachmentLock.withLock { link.asked.remove(part.key) }
            receiving.receiver.cancel()
            return
        }
        receiving.receiver.write(part.bytes)
        receiving.hash.update(part.bytes)
        receiving.received += part.bytes.size
        if (receiving.received < receiving.size) return
        link.receiving.remove(part.key)
        if (receiving.hash.digestHex() != receiving.item.sha256) {
            // Not the bytes its device signed: dropped, and not asked for again until another version is offered
            receiving.receiver.cancel()
            link.attachmentLock.withLock {
                link.asked.remove(part.key)
                link.offered.remove(part.key)
            }
            return
        }
        receiving.receiver.complete()
        link.attachmentLock.withLock {
            link.asked.remove(part.key)
            if (link.offered[part.key]?.version == part.version) link.offered.remove(part.key)
        }
        // Kept as it came: given on with the signature of its device; kept otherwise (e.g. merged with the one here): it goes back
        val kept = attachments.version(link.documentId, part.key)
        if (kept == part.version) itemSignatures.keep(link.documentId, part.key, receiving.item)
        else if (kept != null) {
            val canSignNew = MembershipCoordinator.allows(sharing.unionOf(link.documentId)?.roleOf(device), Permission.WRITE_OPERATIONS)
            itemSignatures.signed(attachments, link.documentId, part.key, canSignNew = canSignNew)?.let {
                link.send(AttachmentVersions(mapOf(part.key to it)))
            }
        }
        askForOffered(link)
    }

    /** The hash of the first [received] bytes of [item] of [key], kept from a transfer interrupted; `null` when it is not here. */
    private suspend fun partialHashOf(documentId: String, key: String, item: ItemVersion, received: Long, take: Boolean = false): Sha256? = partialLock.withLock {
        val id = Triple(documentId, key, item.version)
        val kept = (if (take) partialHashes.remove(id) else partialHashes[id]) ?: return@withLock null
        kept.takeIf { it.first == received && item.sha256 == it.third }?.second
    }

    /** Keeps the hash of what came of [receiving], so that its transfer may go on from there. */
    private suspend fun keepPartialHash(documentId: String, key: String, receiving: Receiving) = partialLock.withLock {
        if (receiving.received <= 0) return@withLock
        if (partialHashes.size >= MAX_PARTIAL_HASHES) partialHashes.remove(partialHashes.keys.first())
        partialHashes[Triple(documentId, key, receiving.version)] = Triple(receiving.received, receiving.hash, receiving.item.sha256)
    }

    /** An item beside the document [AttachmentChange.documentId] changed here: the others are told. */
    private suspend fun onAttachmentChanged(change: AttachmentChange) {
        val targets = connections.filter { it.documentId == change.documentId && it.authorized && it.sync != null }
        if (targets.isEmpty()) return
        val canSignNew = MembershipCoordinator.allows(sharing.unionOf(change.documentId)?.roleOf(device), Permission.WRITE_OPERATIONS)
        val signed = itemSignatures.signed(attachments ?: return, change.documentId, change.key, canSignNew = canSignNew) ?: return
        for (link in targets) link.send(AttachmentVersions(mapOf(change.key to signed)))
    }

    // ==========================================================
    // Presence
    // ==========================================================

    /**
     * The presence of another device: kept with the whole stroke it is drawing, and relayed to the
     * other devices on the document, as it came. Taken only signed by the device of its replica,
     * a member of the document ([checkedPresence]).
     */
    private suspend fun onPresence(link: Link, signed: PresenceMessage) {
        val message = checkedPresence(link, signed) ?: return
        val updated = presenceRelay.recordIncoming(link, message, replica()) ?: return
        // A device renamed meanwhile
        link.peer?.takeIf { it.replica == updated.replica && it.name != updated.name }?.let { old ->
            val renamed = old.copy(name = updated.name)
            link.peer = renamed
            connected.update { peers -> peers.map { if (it === old) renamed else it } }
        }
        val targets = connections.filter { it.documentId == updated.documentId && it !== link && it.authorized }
        targets.forEach { it.trySend(signed) }
    }

    /**
     * The presence of [signed] when it is signed by its device, the device of its replica on the
     * document of [link] and a member of it; `null` otherwise. What the device at the other end of
     * [link] made itself and does not check fails the connection; what it relays is dropped (it may
     * be honest, the device that made it may not be connected here).
     */
    private suspend fun checkedPresence(link: Link, signed: PresenceMessage): PresenceContent? {
        val fromPeer = link.peer?.device == signed.device
        fun refused(reason: String): PresenceContent? = if (fromPeer) throw SyncException(reason) else null
        if (!DeviceIdentity.verify(signed.device, presenceProof(link.documentId, signed.content), signed.proof)) return refused("A presence not signed by its device")
        val content = SyncCodec.decodePresence(signed.content) ?: return refused("A presence not understood")
        val presence = content.presence
        if (presence.documentId != link.documentId) return refused("The presence of another document")
        if (presence.replica == replica()) return content
        if (unionOf(link.documentId)?.deviceOf(presence.replica) != signed.device) return refused("A presence not of the device of its replica")
        return content
    }

    private companion object {
        /** The most operations in a message. */
        const val MAX_BATCH = 200

        /** The changes of a folder waiting for the ones before them on a connection, at most (a device sending only later ones fills nothing). */
        const val MAX_PENDING_CATALOG = 20_000

        /** How long the changes of the documents settle before their heads are told again. */
        const val HEADS_SETTLE_MS = 2_000L

        /** How long a document worked on here stays wanted after its last presence. */
        const val WORKED_ON_MS = 30_000L

        /** How long a connection about a document of a shared folder no longer wanted stays open idle. */
        const val IDLE_CLOSE_MS = 30_000L

        /** The operations of a connection waiting for their membership, at most (what another device sends is bounded). */
        const val MAX_DEFERRED: Int = 20_000

        /** The verified out-of-order operations buffered on a connection, at most. */
        const val MAX_PENDING: Int = 20_000

        /** Outbox queue depth per link. */
        const val OUTBOX_CAPACITY: Int = 1_024

        /** Concurrent resource streaming uploads permitted across all links. */
        const val MAX_RESOURCE_UPLOADS: Int = 4

        /** The changes refused counted for each item, replica and reason, at most (see [refusedOf]). */
        const val MAX_REFUSED: Int = 1_000

        /** The heads of a space taken from another device, at most. */
        const val MAX_HEADS = 100_000

        const val CHUNK_SIZE = 256 * 1024

        /** How long a connection lives after its last messages (e.g. telling a device it was removed). */
        const val CLOSE_DELAY_MS = 500L
        const val NONCE_SIZE = 16

        /** How often the whole presence is sent again (see [updatePresence]). */
        const val WHOLE_PRESENCE_MS = 500L
        const val MAX_RESOURCE_SIZE = 512L * 1024 * 1024
        const val MAX_ATTACHMENT_SIZE = 4L * 1024 * 1024 * 1024

        /** The transfers interrupted whose hash is kept to go on, at most. */
        const val MAX_PARTIAL_HASHES = 64
        const val ATTACHMENT_PARTS_AHEAD = 4

        /** The proofs of the last operations kept in memory by document (see [DocumentSync.proofsOf]). */
        const val RECENT_PROOFS = 1024

        /**
         * How long the changes of a document stop before this device says again what it has (see
         * [tellVersions]): one message after a burst of changes.
         */
        const val QUIET_MS = 2_000L

        /**
         * The largest frame of a device not authorized yet (see [Link.authorized]): its hello, a
         * membership of about a thousand members, an admission.
         */
        const val HANDSHAKE_FRAME_SIZE = 256 * 1024

        /** The incoming channels of devices not known yet at once (see [strangers]). */
        const val MAX_STRANGERS = 16
    }
}

/**
 * One way this device connects about a document or a shared folder (see
 * [SyncEngine.connectionAccesses]): the document's own sharing, a shared folder it is in, a shared
 * folder's own sharing, or an invitation joined.
 */
public class ConnectionAccess internal constructor(
    /** The document, or the shared folder. */
    public val documentId: String,
    /** Its keys through this access, the current one first (an older one for a device still on it). */
    public val keys: List<DocumentKey>,
    /** The members reached through it; `null` while this device joins it (through the owner only). */
    public val membership: Membership?,
    /**
     * The tag the devices reaching it announce it by, when it is not announced itself: the tag of
     * the shared folder it goes through (its documents are not announced each); `null` otherwise.
     */
    public val announcedTag: String?
)
