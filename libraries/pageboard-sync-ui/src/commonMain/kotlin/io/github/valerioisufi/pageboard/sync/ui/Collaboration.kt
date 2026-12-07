package io.github.valerioisufi.pageboard.sync.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.rememberCoroutineScope
import androidx.lifecycle.compose.LifecycleResumeEffect
import io.github.valerioisufi.pageboard.model.DocumentAttachments
import io.github.valerioisufi.pageboard.platform.DeviceProfile
import io.github.valerioisufi.pageboard.platform.dataDirectory
import io.github.valerioisufi.pageboard.store.DocumentStore
import io.github.valerioisufi.pageboard.store.OpenDocuments
import io.github.valerioisufi.pageboard.store.PreferenceStore
import io.github.valerioisufi.pageboard.store.space.CatalogItemKind
import io.github.valerioisufi.pageboard.store.space.SpaceLibrary
import io.github.valerioisufi.pageboard.store.space.SpaceStore
import io.github.valerioisufi.pageboard.sync.InMemoryAddressBook
import io.github.valerioisufi.pageboard.sync.InternetSync
import io.github.valerioisufi.pageboard.sync.InMemoryMailboxCursors
import io.github.valerioisufi.pageboard.sync.PreferenceMailboxCursors
import io.github.valerioisufi.pageboard.sync.MailboxStatus
import io.github.valerioisufi.pageboard.sync.MailboxVisits
import io.github.valerioisufi.pageboard.sync.InvitationGrant
import io.github.valerioisufi.pageboard.sync.JoinRequest
import io.github.valerioisufi.pageboard.sync.JoinStatus
import io.github.valerioisufi.pageboard.sync.Peer
import io.github.valerioisufi.pageboard.sync.PreferenceAddressBook
import io.github.valerioisufi.pageboard.sync.Presence
import io.github.valerioisufi.pageboard.sync.SpaceRoot
import io.github.valerioisufi.pageboard.sync.StoreSharedDocuments
import io.github.valerioisufi.pageboard.sync.RefusedChanges
import io.github.valerioisufi.pageboard.sync.SyncEngine
import io.github.valerioisufi.pageboard.sync.SyncTokenProvider
import io.github.valerioisufi.pageboard.sync.WaitingChanges
import io.github.valerioisufi.pageboard.sync.protocol.Grant
import io.github.valerioisufi.pageboard.sync.protocol.Capability
import io.github.valerioisufi.pageboard.sync.ItemAccess
import io.github.valerioisufi.pageboard.sync.SyncNetwork
import io.github.valerioisufi.pageboard.sync.iroh.IrohInternet
import io.github.valerioisufi.pageboard.sync.iroh.IrohSync
import io.github.valerioisufi.pageboard.sync.iroh.IrohTransport
import io.github.valerioisufi.pageboard.sync.iroh.NativeMlsGroupService
import io.github.valerioisufi.pageboard.sync.lan.LanCheck
import io.github.valerioisufi.pageboard.sync.lan.LanDiscovery
import io.github.valerioisufi.pageboard.sync.protocol.DeviceIdentity
import io.github.valerioisufi.pageboard.sync.protocol.InMemoryMlsGroupService
import io.github.valerioisufi.pageboard.sync.protocol.Invitation
import io.github.valerioisufi.pageboard.sync.protocol.InvitationKind
import io.github.valerioisufi.pageboard.sync.protocol.Member
import io.github.valerioisufi.pageboard.sync.protocol.Membership
import io.github.valerioisufi.pageboard.sync.protocol.MlsGroupService
import io.github.valerioisufi.pageboard.sync.protocol.Replica
import io.github.valerioisufi.pageboard.sync.protocol.Role
import io.github.valerioisufi.pageboard.sync.protocol.Route
import io.github.valerioisufi.pageboard.sync.protocol.SyncException
import io.github.valerioisufi.pageboard.sync.ui.generated.resources.Res
import io.github.valerioisufi.pageboard.sync.ui.generated.resources.sync_shared_folder
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.jetbrains.compose.resources.getString
import io.github.valerioisufi.pageboard.sync.protocol.ExperimentalSyncApi

/** How long the devices of the local network are looked for (see [Collaboration.nearbyHosts]). */
private const val NEARBY_WAIT_MS = 3_000L

/** How long the devices are looked for before saying that nobody was found. */
private const val NOBODY_FOUND_AFTER_MS = 30_000L

/**
 * Working on the documents with the other devices (GRASP Controller of sharing and joining the
 * documents of an application): the documents shared are kept the same on every device as long as
 * the devices are on the same network, or wherever they are over the internet when the
 * application gives [internet] and the user turns it on ([internetSettings]); the documents
 * received go to the folder named by [sharedFolderName] in the library.
 *
 * The device sharing a document is its owner: it gives the invitations (with the role of the
 * devices joining with them, and whether it approves them first), changes the roles of the
 * members, removes them and ends the sharing. The devices show themselves with the name the user
 * chose ([DeviceProfile]) and prove who they are ([DeviceIdentity], kept by the system).
 *
 * The data the extensions keep beside the documents ([attachments], e.g. the lectures) travel
 * with them.
 *
 * When the store keeps spaces ([SpaceStore], the stores of the libraries do), whole folders and
 * the library are shared too ([shareFolder], see `docs/plans/shared-folders.md`): what they hold is kept
 * the same on every device of their members, the notes and folders added later too.
 *
 * The devices are looked for only once allowed to use the local network ([requestAccess]: the
 * permission of Android 17; asked when a document is shared or joined, or at the start when some
 * are shared already).
 */
@ExperimentalSyncApi
public class Collaboration(
    documents: OpenDocuments,
    private val discovery: LanDiscovery,
    private val sharedFolderName: suspend () -> String,
    internal val scope: CoroutineScope,
    attachments: DocumentAttachments? = null,
    identity: DeviceIdentity = DeviceIdentity.ofThisDevice(),
    private val internet: InternetSync? = null,
    mls: MlsGroupService? = null
) {
    private val store: DocumentStore = documents.store
    private val shared = StoreSharedDocuments(store, documents)
    private val mutex = Mutex()
    private var sync: IrohSync? = null
        set(value) {
            field = value
            syncState.value = value
        }
    private val syncState = MutableStateFlow<IrohSync?>(null)
    private var syncHasDiscovery = false
    private var syncRelaysEnabled = false
    private var internetNetwork: SyncNetwork? = null
    private val online = MutableStateFlow(false)
    private val settingsStore = InternetSettingsStore()
    private val internetSettingsState = MutableStateFlow(if (internet != null) settingsStore.load() else InternetSettings())

    /** Whether this device can work with the others over the internet (the application gives it, and it works here). */
    public val isInternetAvailable: Boolean get() = internet?.isAvailable == true

    /** Whether this device works with the others over the internet, and through which relay (see [setInternet]). */
    public val internetSettings: StateFlow<InternetSettings> = internetSettingsState.asStateFlow()

    /** Asks for the permission to use the local network (set by [CollaborationAccess]). */
    internal var requestAccess: suspend () -> Boolean = { true }

    /**
     * The shared folders of this device, kept in step with the library, when the store keeps them.
     * A document shared on its own is taken into the folder it is in, besides its own sharing (see
     * `docs/plans/shared-access.md`), but for PencilNotes's rule: the documents owned by others stay
     * out of the shared folders and of the shared library ([isOwnedByOthers]); and what the sharing
     * does not allow ([SyncEngine.keepsApart]).
     */
    private val library: SpaceLibrary? = (store as? SpaceStore)?.let { spaces ->
        SpaceLibrary(store, spaces, scope, keptApart = { spaceId, documentId, secret ->
            isOwnedByOthers(secret, identity.publicKey) || engine.keepsApart(spaceId, documentId)
        })
    }

    public val engine: SyncEngine = SyncEngine(
        documents, shared, scope, { DeviceProfile.name.value },
        attachments = attachments, identity = identity, receivedFolder = ::sharedFolder,
        // Where the other members can be reached, kept with the preferences of the store
        addressBook = (store as? PreferenceStore)?.let(::PreferenceAddressBook) ?: InMemoryAddressBook(),
        spaces = library,
        // Where each mailbox of the store was read up to, kept with the preferences of the store too
        mailboxCursors = (store as? PreferenceStore)?.let(::PreferenceMailboxCursors) ?: InMemoryMailboxCursors(),
        mls = mls ?: InMemoryMlsGroupService(identity)
    )

    /** The visits to the store of the changes kept for the devices offline, when the settings name one. */
    private var visits: MailboxVisits? = null
    private var background = false
    private var tokenProvider: SyncTokenProvider? = null

    /**
     * Who has the document or the shared folder [id], and through what (see [ItemAccess] and
     * `docs/plans/shared-access.md`).
     */
    public suspend fun accessOf(id: String): ItemAccess? = engine.accessOf(id)

    /** The name of the shared folder [spaceId] in this library: the name of its root, `null` for the library. */
    public suspend fun titleOfSpace(spaceId: String): String? {
        val root = library?.spaces()?.firstOrNull { it.id == spaceId }?.rootFolderId ?: return null
        return store.folders.first().firstOrNull { it.id == root }?.name
    }

    /** The root of the shared folder [spaceId] in this library (`Result.success(null)`: the library itself); `null` when it is not here. */
    internal suspend fun rootOfSpace(spaceId: String): Result<String?>? =
        library?.spaces()?.firstOrNull { it.id == spaceId }?.let { Result.success(it.rootFolderId) }

    /**
     * The names of the notes and folders inside the shared folder [spaceId] that have a sharing of
     * their own: they stay shared with their people when it ends or is left.
     */
    internal suspend fun sharedInside(spaceId: String): List<String> {
        val library = library ?: return emptyList()
        val secrets = store.sharingSecrets().keys
        val names = store.documents.first().associate { it.id to it.name }
        return library.view(spaceId).mapNotNull { entry ->
            when {
                entry.kind == CatalogItemKind.FOLDER && entry.sharedAs != null -> entry.name
                entry.kind == CatalogItemKind.DOCUMENT && entry.id in secrets -> names[entry.id]
                else -> null
            }
        }.sorted()
    }

    /**
     * Where the shared folder of [invitation] already is in this library, inside another shared
     * folder this device is in (see [SpaceRoot.InPlace]): the name of the folder; `null` when it is
     * not here.
     */
    internal suspend fun placeOf(invitation: Invitation): String? {
        if (invitation.kind != InvitationKind.FOLDER) return null
        val folder = library?.namedRootOf(invitation.documentId) ?: return null
        return store.folders.first().firstOrNull { it.id == folder }?.name
    }

    /** The changes of other devices to the document or shared folder [itemId] waiting here, and why (see [SyncEngine.waitingOf]). */
    internal suspend fun waitingOf(itemId: String): List<WaitingChanges> = engine.waitingOf(itemId)

    /** The changes of other devices to the document or shared folder [itemId] refused here, and why (see [SyncEngine.refusedOf]). */
    internal suspend fun refusedOf(itemId: String): List<RefusedChanges> = engine.refusedOf(itemId)

    /**
     * The shared folders this device may only read, of the item [itemId] (the item itself, a shared
     * folder, and the ones around it), to which it does not pass on what the library holds
     * otherwise (see [SpaceLibrary.notPassedOn]): their identifiers.
     */
    internal suspend fun notPassedOn(itemId: String): List<String> {
        val library = library ?: return emptyList()
        val own = library.spaces().firstOrNull { it.id == itemId }
        val ownRoot = own?.rootFolderId
        val around = when {
            own == null -> library.spacesOf(itemId)
            ownRoot != null -> library.spacesOf(ownRoot)
            else -> emptyList()
        }
        return (listOfNotNull(own) + around).filter { it.readOnly && library.notPassedOn(it.id).isNotEmpty() }.map { it.id }
    }

    /** Whether the editors of the shared folder [spaceId] may share what is inside it too (see [Capability.SHARE_INSIDE]). */
    public fun editorsShareInside(spaceId: String): Boolean =
        engine.spaceMemberships.value[spaceId]?.grantsOf(Capability.SHARE_INSIDE)?.any { it.role == Role.EDITOR } == true

    /**
     * Lets the editors of the shared folder [spaceId] share what is inside it too, or not (this
     * device is its owner): one choice for sharing an item of it on its own and bringing in one
     * shared on its own (decided by the maintainer, see `docs/plans/shared-access.md`). The other
     * grants are kept.
     */
    public suspend fun setEditorsShareInside(spaceId: String, editors: Boolean) {
        val membership = engine.spaceMemberships.value[spaceId] ?: return
        val inside = setOf(Capability.SHARE_INSIDE, Capability.BRING_SHARED)
        val kept = membership.grants.filter { it.capability !in inside }
        engine.setGrants(spaceId, kept + if (editors) inside.map { Grant(it, Role.EDITOR) } else emptyList())
    }

    /**
     * The shared folder around [folderId] that does not let this device share what is inside it,
     * named (`null` for the library); nothing when every one does.
     */
    public suspend fun refusedInside(folderId: String): Result<String?>? {
        val library = library ?: return null
        val refusing = library.spacesOf(folderId).firstOrNull { space ->
            val membership = engine.spaceMemberships.value[space.id] ?: return@firstOrNull false
            membership.memberOf(device) ?: return@firstOrNull true
            !membership.holds(Capability.SHARE_INSIDE, Replica.of(device), Long.MAX_VALUE)
        } ?: return null
        return Result.success(titleOfSpace(refusing.id))
    }

    /** Whether folders and the library can be shared here (the store keeps spaces). */
    public val sharesFolders: Boolean get() = library != null

    /** Who works on each shared folder and on its documents, and with what role (as its owner decided). */
    public val spaceMemberships: StateFlow<Map<String, Membership>> get() = engine.spaceMemberships

    /** The names of the folders, by identifier. */
    internal val folderNames: Flow<Map<String, String>> = store.folders.map { list -> list.associate { it.id to it.name } }

    /** The devices connected, with the document each one works on. */
    public val peers: StateFlow<List<Peer>> get() = engine.peers

    /** Who works on each shared document, and with what role (as its owner decided). */
    public val memberships: StateFlow<Map<String, Membership>> get() = engine.memberships

    /** This device among the members (see [Member.device]). */
    public val device: String get() = engine.device

    /** The devices waiting for this device, the owner, to approve them. */
    public val joinRequests: StateFlow<List<JoinRequest>> get() = engine.joinRequests

    /** The titles of the documents, by identifier. */
    internal val documentTitles: Flow<Map<String, String>> = store.documents.map { list -> list.associate { it.id to it.name } }

    /** The documents being joined with an invitation, and where each one is. */
    public val joining: StateFlow<Map<String, JoinStatus>> get() = engine.joining

    /** Where the other devices are on the documents. */
    public val presences: StateFlow<List<Presence>> get() = engine.presences

    /** Whether a device with another version of the application was met (see [SyncEngine.otherVersionMet]). */
    public val otherVersionMet: StateFlow<Boolean> get() = engine.otherVersionMet

    /** Whether this device works with the devices of the network (allowed to and started). */
    internal val isOnline: StateFlow<Boolean> = online.asStateFlow()

    /**
     * Why the devices do not work together yet, while this device looks for them: what the
     * discovery reports, the devices that do not answer, nobody found after a while.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    internal val problems: Flow<List<SharingProblem>> = syncState.flatMapLatest { activeSync ->
        if (activeSync == null) {
            flowOf(emptyList())
        } else {
            val lookedLong = flow {
                emit(false)
                delay(NOBODY_FOUND_AFTER_MS)
                emit(true)
            }
            combine(activeSync.problems, activeSync.devices, engine.peers, lookedLong, internetSettingsState) { problems, devices, peers, long, internet ->
                sharingProblems(problems, devices, connected = peers.isNotEmpty(), lookedLong = long, internetOff = isInternetAvailable && !internet.enabled)
            }
        }
    }.distinctUntilChanged()

    /**
     * Checks the local network now (see [IrohSync.check]), starting it if needed: the report, and
     * whether the local network could be used (the permission of Android 17 refused: not).
     */
    internal suspend fun check(): CheckResult {
        val current = if (start()) mutex.withLock { sync } else null
        val internet = internetCheck()
        current ?: return CheckResult(LanCheck(false, null, null, null, emptyList(), discovery.problems.value), started = false, internet = internet)
        return CheckResult(current.check(), started = true, internet = internet)
    }

    /** What the network of the internet says of itself, the devices named as the memberships name them; `null` while it is off. */
    @OptIn(ExperimentalSyncApi::class)
    private suspend fun internetCheck(): InternetCheck? {
        val network: SyncNetwork? = mutex.withLock {
            if (internet === IrohInternet && internetSettingsState.value.enabled) sync else internetNetwork
        }
        val check = network?.report() ?: return null
        val names = (engine.memberships.value.values + engine.spaceMemberships.value.values)
            .flatMap { it.members }.associate { it.device to it.name }
        return InternetCheck(check, names)
    }

    init {
        // The shared folders follow the library from the start, their documents their sharing
        library?.let { library ->
            scope.launch {
                library.start()
                engine.followSpaces()
            }
        }
        // Connected to some devices: going on in the background too
        scope.launch {
            engine.peers.map { peers -> peers.map { it.documentId }.distinct().size }.distinctUntilChanged().collect { documents ->
                BackgroundSync.update(active = documents > 0, documents = documents)
            }
        }
    }

    /**
     * Starts looking for the devices of the network, once allowed to (and over the internet, if
     * turned on); returns whether started.
     */
    public suspend fun start(): Boolean {
        if (online.value) {
            startInternet()
            return true
        }
        if (!requestAccess()) {
            startInternet()
            return false
        }
        mutex.withLock { online.value = true }
        ensureUnifiedSync(wantDiscovery = true)
        if (internet != null && internet !== IrohInternet) startInternet()
        return true
    }

    /**
     * Shares the document [documentId] (titled [title]), this device becoming its owner if it is
     * not shared yet: a new invitation for the devices joining as [role], approved first when
     * [approval]; `null` when this device is not the owner.
     */
    public suspend fun share(documentId: String, title: String, role: Role = Role.EDITOR, approval: Boolean = false): Invitation? {
        val invitation = engine.invite(documentId, title, role, approval)
        if (start()) sync?.announce()
        return invitation
    }

    /**
     * Shares the folder [folderId] (`null`: the library), titled [title], this device becoming its
     * owner if it is not shared yet: a new invitation, as [share]; `null` when the folders cannot be
     * shared here, the folder is in a shared folder or holds one, or this device is not its owner.
     */
    public suspend fun shareFolder(folderId: String?, title: String, role: Role = Role.EDITOR, approval: Boolean = false): Invitation? {
        val spaceId = spaceOf(folderId) ?: engine.shareSpace(folderId) ?: return null
        return share(spaceId, title, role, approval)
    }

    /** The shared folder whose root is [folderId] (`null`: the library), `null` when it is not shared. */
    public suspend fun spaceOf(folderId: String?): String? = library?.spaces()?.firstOrNull { it.rootFolderId == folderId }?.id

    /** The invitations of the document or shared folder [documentId] given by this device, its owner, as links. */
    public suspend fun invitationsOf(documentId: String, title: String): List<Pair<InvitationGrant, Invitation>> {
        val kind = library?.spaces()?.firstOrNull { it.id == documentId }
            ?.let { if (it.rootFolderId == null) InvitationKind.LIBRARY else InvitationKind.FOLDER } ?: InvitationKind.DOCUMENT
        return engine.invitationsOf(documentId).map { it to engine.invitationOf(documentId, title, it, kind = kind) }
    }

    /** Revokes an invitation: nobody joins with it anymore. */
    public suspend fun revokeInvitation(documentId: String, grant: InvitationGrant) {
        engine.revokeInvitation(documentId, grant.id)
        sync?.announce()
    }

    /** Approves (or refuses) a device joining. */
    public fun answer(request: JoinRequest, approve: Boolean): Unit = engine.answer(request, approve)

    /**
     * The hosts of the devices found on the local network within [waitMs] (e.g. to reach a service
     * of the application on another device).
     */
    public suspend fun nearbyHosts(waitMs: Long = NEARBY_WAIT_MS): List<String> {
        val hosts = mutableSetOf<String>()
        withTimeoutOrNull(waitMs) {
            discovery.services.collect { services -> services.mapTo(hosts) { it.host } }
        }
        return hosts.toList()
    }

    /** Gives a member another role (this device is the owner). */
    public suspend fun setRole(documentId: String, member: String, role: Role): Unit = engine.setRole(documentId, member, role)

    /** Removes a member: the document gets a new key it does not have (this device is the owner). */
    public suspend fun removeMember(documentId: String, member: String): Unit = engine.removeMember(documentId, member)

    /**
     * Stops sharing the document [documentId]: for every device when this one is its owner (each
     * one keeps its copy), otherwise this device leaves it.
     */
    internal suspend fun stopSharing(documentId: String) {
        engine.unshare(documentId)
        sync?.announce()
    }

    /**
     * Joins the document or the shared folder of the invitation [link] (a folder going where
     * [root] says): the invitation, or `null` when it is not one.
     */
    public suspend fun join(link: String, root: SpaceRoot = SpaceRoot.NewFolder): Invitation? {
        val invitation = Invitation.parse(link) ?: return null
        if (invitation.kind != InvitationKind.DOCUMENT) engine.joinSpace(invitation, root)
        if (start()) sync?.join(invitation) else engine.join(invitation)
        // Over the internet too when a custom InternetSync is separate from the unified node
        mutex.withLock { internetNetwork }?.join(invitation)
        return invitation
    }

    /** Shows this device as [name] to the others (blank: the name of the device). */
    public suspend fun rename(name: String?) {
        DeviceProfile.rename(name)
        sync?.announce()
    }

    /**
     * Makes again at once the connections lost (e.g. when the application comes back to the
     * foreground: the system may have closed them meanwhile).
     */
    public suspend fun refresh() {
        val (currentSync, internet) = mutex.withLock { sync to internetNetwork }
        currentSync?.refresh(networkChanged = true)
        internet?.refresh(networkChanged = true)
        mutex.withLock { visits }?.visitSoon()
    }

    /**
     * The application goes to the background ([value]) or comes back: the store is visited less
     * often meanwhile (see [MailboxVisits]).
     */
    public suspend fun inBackground(value: Boolean) {
        val visits = mutex.withLock {
            background = value
            visits
        }
        visits?.inBackground(value)
    }

    /** A visit to the store now, before the application goes to the background: what waits for the devices offline is left. */
    public suspend fun beforeBackground() {
        mutex.withLock { visits }?.beforeBackground()
    }

    /** What the visits to the store found of the item [itemId] (see [SyncEngine.mailboxOf]). */
    internal suspend fun mailboxOf(itemId: String): MailboxStatus? = engine.mailboxOf(itemId)

    /** Whether a store of the changes kept for the devices offline is in use. */
    internal suspend fun usesStore(): Boolean = mutex.withLock { visits != null }

    /** Whether some documents are shared with other devices already. */
    internal suspend fun hasSharedDocuments(): Boolean = store.sharingSecrets().isNotEmpty() || library?.spaces()?.isNotEmpty() == true

    /** Stops working with the other devices (started again by [start]). */
    public suspend fun stop() {
        val (oldSync, oldInternet, oldVisits) = mutex.withLock {
            Triple(
                sync.also { sync = null; syncHasDiscovery = false; syncRelaysEnabled = false },
                internetNetwork.also { internetNetwork = null },
                visits.also { visits = null }
            ).also { online.value = false }
        }
        oldSync?.stop()
        oldInternet?.stop()
        oldVisits?.stop()
    }

    /**
     * Works with the others over the internet or not, through the relay of [settings] (kept for
     * the next starts): the connections over the internet start again with them.
     */
    public suspend fun setInternet(settings: InternetSettings) {
        if (settings == internetSettingsState.value) return
        settingsStore.save(settings)
        internetSettingsState.value = settings
        reconfigureInternet()
    }

    /**
     * Configures an account-agnostic [provider] for issuing per-user scoped relay and mailbox
     * tokens, restarting active internet connections when internet sync is already enabled.
     */
    public suspend fun setTokenProvider(provider: SyncTokenProvider?) {
        val changed = mutex.withLock {
            val diff = tokenProvider !== provider
            tokenProvider = provider
            diff
        }
        if (changed && internet != null && internetSettingsState.value.enabled) {
            reconfigureInternet()
        }
    }

    /**
     * Returns the opaque 64-character hex identifiers of active mailboxes for registering silent
     * push wakeups with an application push service without exposing document keys.
     */
    public suspend fun activeMailboxIds(): Set<String> = engine.activeMailboxIds()

    /**
     * Performs a one-shot mailbox synchronization pass inside a platform background wakeup guard,
     * intended to be invoked from APNs/FCM silent push or OS background work handlers.
     */
    public suspend fun syncMailboxNow(timeoutMs: Long = 20_000L): WakeupOutcome {
        val visit = BackgroundSync.runWakeup(timeoutMs) {
            val activeVisits = mutex.withLock { visits }
            if (activeVisits != null) {
                activeVisits.visit()
            } else {
                val settings = internetSettingsState.value
                val provider = internet?.takeIf { settings.enabled && it.isAvailable } ?: return@runWakeup null
                val activeTokenProvider = mutex.withLock { tokenProvider }
                val mailboxes = provider.mailboxStoreWith(scope, settings.relay, settings.token, settings.store, activeTokenProvider)
                    ?: return@runWakeup null
                try {
                    engine.visit(mailboxes)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
            }
        } ?: return WakeupOutcome.FAILED
        return if (visit.taken > 0) WakeupOutcome.NEW_DATA else WakeupOutcome.NO_DATA
    }

    private suspend fun reconfigureInternet() {
        val resetUnified = internet == null || internet === IrohInternet
        val (oldSync, oldInternet, oldVisits) = mutex.withLock {
            Triple(
                if (resetUnified) sync.also { sync = null; syncHasDiscovery = false; syncRelaysEnabled = false } else null,
                internetNetwork.also { internetNetwork = null },
                visits.also { visits = null }
            )
        }
        oldSync?.stop()
        oldInternet?.stop()
        oldVisits?.stop()
        // Over the internet once some documents or spaces are shared (or when sharing/joining)
        if (online.value || hasSharedDocuments()) {
            if (online.value) ensureUnifiedSync(wantDiscovery = true)
            if (internet !== IrohInternet || !online.value) startInternet()
        }
    }

    /** Ensures the single unified [IrohSync] node matches the active discovery and relay settings. */
    private suspend fun ensureUnifiedSync(wantDiscovery: Boolean, allowRelays: Boolean = true) {
        if (!IrohTransport.isAvailable) return
        val settings = internetSettingsState.value
        val wantRelays = allowRelays && internet === IrohInternet && settings.enabled
        if (!wantDiscovery && !wantRelays) return

        var previous: IrohSync? = null
        val created = mutex.withLock {
            val current = sync
            if (current != null && syncHasDiscovery == wantDiscovery && syncRelaysEnabled == wantRelays) {
                return
            }
            previous = current
            IrohInternet.unifiedNetwork(
                engine = engine,
                scope = scope,
                discovery = if (wantDiscovery) discovery else null,
                deviceName = { DeviceProfile.name.value },
                relaysEnabled = wantRelays,
                relay = settings.relay,
                token = settings.token,
                tokenProvider = tokenProvider
            ).also {
                sync = it
                syncHasDiscovery = wantDiscovery
                syncRelaysEnabled = wantRelays
            }
        }
        previous?.stop()
        if (mutex.withLock { sync !== created }) {
            created.stop()
            return
        }
        try {
            created.start()
        } catch (_: SyncException) {
            val shouldFallback = mutex.withLock {
                val isCurrent = sync === created
                if (isCurrent) {
                    sync = null
                    syncHasDiscovery = false
                    syncRelaysEnabled = false
                }
                isCurrent && wantRelays && wantDiscovery
            }
            created.stop()
            if (shouldFallback) ensureUnifiedSync(wantDiscovery = true, allowRelays = false)
            return
        }
        if (mutex.withLock { sync !== created }) {
            created.stop()
            return
        }
        if (wantRelays) startMailboxVisits(settings, expectedUnified = created, expectedInternet = null)
    }

    /** Starts working over the internet, when turned on and possible. */
    private suspend fun startInternet() {
        val settings = internetSettingsState.value
        val provider = internet?.takeIf { settings.enabled && it.isAvailable } ?: return
        if (provider === IrohInternet) {
            ensureUnifiedSync(wantDiscovery = online.value)
            return
        }
        val network = mutex.withLock {
            if (internetNetwork != null) return
            provider.networkWith(engine, scope, settings.relay, settings.token, tokenProvider).also { internetNetwork = it }
        }
        // Started outside of the lock: it waits for its relay
        try {
            network.start()
        } catch (_: SyncException) {
            mutex.withLock { if (internetNetwork === network) internetNetwork = null }
            return
        }
        startMailboxVisits(settings, expectedUnified = null, expectedInternet = network, provider = provider)
    }

    private suspend fun startMailboxVisits(
        settings: InternetSettings,
        expectedUnified: IrohSync?,
        expectedInternet: SyncNetwork?,
        provider: InternetSync? = internet
    ) {
        val activeTokenProvider = mutex.withLock { tokenProvider }
        val mailboxes = provider?.mailboxStoreWith(scope, settings.relay, settings.token, settings.store, activeTokenProvider) ?: return
        mutex.withLock {
            val matches = when {
                expectedUnified != null -> sync === expectedUnified
                expectedInternet != null -> internetNetwork === expectedInternet
                else -> false
            }
            if (visits != null || !matches) return
            visits = MailboxVisits(engine, mailboxes, scope, changes = store.documents).also {
                it.inBackground(background)
                it.start()
            }
        }
    }

    /** What the connection with the device [device] about [documentId] goes through, `null` when not connected. */
    public suspend fun routeOf(documentId: String, device: String): Route? = engine.routeOf(documentId, device)

    /** The folder of the documents received, created the first time. */
    private suspend fun sharedFolder(): String? {
        val name = sharedFolderName()
        suspend fun find() = store.folders.first().firstOrNull { it.parentId == null && it.name == name }?.id
        find()?.let { return it }
        store.createFolder(name, null)
        return find()
    }

    // Dispatches to the legacy 4-arg method when tokenProvider is absent so `InternetSync by ...` delegates still work.
    private fun InternetSync.networkWith(
        engine: SyncEngine,
        scope: CoroutineScope,
        relay: String,
        token: String,
        provider: SyncTokenProvider?
    ): SyncNetwork = if (provider != null) network(engine, scope, relay, token, provider) else network(engine, scope, relay, token)

    private fun InternetSync.mailboxStoreWith(
        scope: CoroutineScope,
        relay: String,
        token: String,
        store: String,
        provider: SyncTokenProvider?
    ) = if (provider != null) mailboxStore(scope, relay, token, store, provider) else mailboxStore(scope, relay, token, store)
}

/**
 * The [Collaboration] of the application, one per process (it listens on the network): the
 * discovery of the devices of this platform, the documents received in a folder named in the
 * language of the application, over the internet too with [internet] (e.g. `IrohInternet` of
 * `pageboard-sync-iroh`) once the user turns it on. It works in [scope] until [Collaboration.stop];
 * each window of the application binds it with [CollaborationAccess].
 */
public fun createCollaboration(
    documents: OpenDocuments,
    attachments: DocumentAttachments? = null,
    internet: InternetSync? = null,
    scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
): Collaboration {
    val identity = DeviceIdentity.ofThisDevice()
    val mls = NativeMlsGroupService.openOrNull(identity, "${dataDirectory().trimEnd('/', '\\')}/mls.db")
    return Collaboration(
        documents, createLanDiscovery(), { getString(Res.string.sync_shared_folder) }, scope, attachments, identity = identity, internet = internet, mls = mls
    )
}

/**
 * The [Collaboration] of the application bound to [identity] (`StoreIdentity.of(documents.store)`).
 */
public fun createCollaboration(
    documents: OpenDocuments,
    identity: DeviceIdentity,
    attachments: DocumentAttachments? = null,
    internet: InternetSync? = null,
    scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
): Collaboration {
    val mls = NativeMlsGroupService.openOrNull(identity, "${dataDirectory().trimEnd('/', '\\')}/mls.db")
    return Collaboration(
        documents, createLanDiscovery(), { getString(Res.string.sync_shared_folder) }, scope, attachments, identity = identity, internet = internet, mls = mls
    )
}

/**
 * Binds [collaboration] to this window: the permission of the local network asked from it, the
 * collaboration started when some documents are shared already, and the connections closed
 * meanwhile made again at once when the window comes back to the foreground. The invitations
 * opened from outside are joined through [CollaborationDialogs].
 */
@Composable
public fun CollaborationAccess(collaboration: Collaboration) {
    val requestAccess = rememberLocalNetworkAccess()
    SideEffect { collaboration.requestAccess = requestAccess }
    LaunchedEffect(collaboration) {
        if (collaboration.hasSharedDocuments()) collaboration.start()
    }
    val scope = rememberCoroutineScope()
    LifecycleResumeEffect(collaboration) {
        scope.launch {
            collaboration.inBackground(false)
            collaboration.refresh()
        }
        // What waits for the devices offline left before the system may suspend the application
        onPauseOrDispose {
            collaboration.scope.launch {
                collaboration.inBackground(true)
                collaboration.beforeBackground()
            }
        }
    }
}

/**
 * The invitations opened from outside of the application (a `pageboard://join` link opened on the
 * device), waiting for [CollaborationDialogs] to join them. Made by the application, which holds it
 * from before any window exists (the platforms give it the links), and given to
 * [CollaborationDialogs].
 */
public class InvitationLinks {
    private val pending = MutableStateFlow<String?>(null)

    internal val link: StateFlow<String?> = pending.asStateFlow()

    /** Opens the invitation [link] (from the platform: an intent, a URL opened...). */
    public fun open(link: String) {
        if (Invitation.parse(link) != null) pending.value = link
    }

    internal fun consume() {
        pending.value = null
    }
}

/**
 * Whether the document of [secret] (its sharing, see `SharingState`) is shared with this device
 * ([device]) by another one: its own sharing is owned by another device. PencilNotes keeps such
 * documents out of its shared folders and library (decided by the maintainer on 2026-11-14, see
 * `docs/plans/shared-access.md`): they reach the user's other devices only if those join them.
 */
internal fun isOwnedByOthers(secret: String, device: String): Boolean {
    val state = io.github.valerioisufi.pageboard.sync.SharingState.decode(secret) ?: return false
    val own = (listOf(state) + state.through).firstOrNull { it.space == null && !it.learned } ?: return false
    return own.owner.isNotEmpty() && own.owner != device
}
