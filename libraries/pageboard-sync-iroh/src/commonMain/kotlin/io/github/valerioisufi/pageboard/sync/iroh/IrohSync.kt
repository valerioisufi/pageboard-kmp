package io.github.valerioisufi.pageboard.sync.iroh

import io.github.valerioisufi.pageboard.platform.currentTimeMillis
import io.github.valerioisufi.pageboard.sync.ConnectionMeasure
import io.github.valerioisufi.pageboard.sync.NetworkReport
import io.github.valerioisufi.pageboard.sync.SyncEngine
import io.github.valerioisufi.pageboard.sync.SyncNetwork
import io.github.valerioisufi.pageboard.sync.lan.DeviceCheck
import io.github.valerioisufi.pageboard.sync.lan.DiscoveryProblem
import io.github.valerioisufi.pageboard.sync.lan.LanCheck
import io.github.valerioisufi.pageboard.sync.lan.LanDevice
import io.github.valerioisufi.pageboard.sync.lan.LanDiscovery
import io.github.valerioisufi.pageboard.sync.lan.LocalPeerAnnouncement
import io.github.valerioisufi.pageboard.sync.protocol.DocumentKey
import io.github.valerioisufi.pageboard.sync.protocol.ExperimentalSyncApi
import io.github.valerioisufi.pageboard.sync.protocol.Invitation
import io.github.valerioisufi.pageboard.sync.protocol.MIN_WIRE_VERSION
import io.github.valerioisufi.pageboard.sync.protocol.SyncException
import io.github.valerioisufi.pageboard.sync.protocol.WIRE_VERSION
import kotlin.time.TimeSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Unified synchronization controller over both the local network and the internet using iroh.
 *
 * When a [LanDiscovery] implementation is supplied, this controller advertises only non-sensitive
 * peer discovery metadata (`v`, `i`, `n` with zero plaintext document tags), feeds discovered peer
 * socket addresses into iroh's `MemoryLookup`, and falls back seamlessly between direct LAN paths,
 * UDP hole punching, and relays.
 */
@ExperimentalSyncApi
public class IrohSync(
    private val engine: SyncEngine,
    private val transport: IrohTransport,
    private val scope: CoroutineScope,
    private val retryMs: Long = 10_000,
    private val firstDelayMs: Long = 3_000,
    private val connectTimeoutMs: Long = 15_000,
    private val discovery: LanDiscovery? = null,
    private val deviceName: () -> String = { "" }
) : SyncNetwork {
    private val mutex = Mutex()

    /** Active dial/session jobs keyed by `(peerIdOrDevice, documentId)`. */
    private val connections = mutableMapOf<Pair<String, String>, ActiveConnection>()

    private data class ActiveConnection(val address: String, val job: Job)

    /** Invitation owner addresses indexed by document identifier. */
    private val owners = mutableMapOf<String, String>()

    /** Latest discovered local peers keyed by their iroh endpoint identifier. */
    private val localAnnouncements = mutableMapOf<String, LocalPeerAnnouncement>()

    /** Most recent self announcement seen through [discovery], or `null` when unseen. */
    private var selfAnnouncement: LocalPeerAnnouncement? = null

    /** Endpoint ID -> SyncEngine device identity resolved via authorized connections or address records. */
    private val endpointToDevice = mutableMapOf<String, String>()

    /** Consecutive dial failures and latest error per local endpoint identifier. */
    private val peerFailures = mutableMapOf<String, Pair<Int, String?>>()

    /** `(endpointId, documentId) -> keyTag` that cleanly declined sharing so we do not tight-loop probe non-members. */
    private val probedTags = mutableMapOf<Pair<String, String>, String>()

    private var job: Job? = null
    private val measured = ConnectionMeasures()
    private val devicesState = MutableStateFlow<List<LanDevice>>(emptyList())

    /** Measurements of the most recent connection attempts (in memory, up to 64). */
    public val measures: StateFlow<List<ConnectionMeasure>> get() = measured.all

    /** Peers currently visible on the local network together with sharing and connectivity status. */
    public val devices: StateFlow<List<LanDevice>> = devicesState.asStateFlow()

    /** Discovery problems reported by [discovery], or an empty list when local discovery is absent. */
    public val problems: StateFlow<List<DiscoveryProblem>> get() = discovery?.problems ?: EMPTY_PROBLEMS

    /** Starts the unified transport, publishes its address, announces on LAN if enabled, and begins syncing. */
    override suspend fun start() {
        if (job != null) return
        transport.start()
        publish()
        announce()
        @OptIn(FlowPreview::class)
        job = scope.launch {
            launch { transport.incoming.collect { engine.accept(it) } }
            if (discovery != null) {
                launch {
                    discovery.services.collect { services ->
                        onDiscoveredServices(services.mapNotNull(LocalPeerAnnouncement::fromService))
                    }
                }
            }
            launch {
                if (firstDelayMs > 0L) delay(firstDelayMs)
                connect(missingOnly = false)
                while (true) {
                    delay(retryMs)
                    publish()
                    connect(missingOnly = true)
                }
            }
            launch {
                merge(
                    engine.addresses.drop(1),
                    engine.memberships.drop(1),
                    engine.spaceMemberships.drop(1),
                    engine.sharingChanged,
                    engine.peers.drop(1)
                )
                    .debounce(DEBOUNCE_MS)
                    .collect {
                        mutex.withLock {
                            probedTags.clear()
                            recomputeDevicesLocked()
                        }
                        connect(missingOnly = false)
                    }
            }
        }
    }

    /** Re-announces this device on [discovery] with updated metadata (name, port, wire version). */
    public suspend fun announce() {
        val discovery = discovery ?: return
        val endpointId = transport.id ?: return
        val port = transport.localPort() ?: return
        val announcement = LocalPeerAnnouncement(endpointId, deviceName(), WIRE_VERSION, port)
        discovery.advertise(endpointId, port, announcement.toTxtAttributes())
    }

    /**
     * Checks local network discovery and reachability for diagnostics.
     */
    public suspend fun check(): LanCheck {
        val listening = transport.isStarted
        val port = transport.localPort()
        val (self, peersSnapshot, devicesList) = mutex.withLock {
            recomputeDevicesLocked()
            Triple(selfAnnouncement, localAnnouncements.values.toList(), devicesState.value)
        }
        val announcedAt = self?.let { if (':' in it.host) "[${it.host}]:${it.port}" else "${it.host}:${it.port}" }
        val announcedReachable = self?.let { listening && port != null && it.port == port }
        val deviceChecks = peersSnapshot.map { peer ->
            val device = devicesList.firstOrNull { it.address == formatSocket(peer) }
                ?: LanDevice(peer.endpointId, peer.name, formatSocket(peer), shared = false, otherVersion = peer.wireVersion !in MIN_WIRE_VERSION..WIRE_VERSION, connected = false)
            if (device.otherVersion) {
                DeviceCheck(device, reachable = false, failure = "incompatible protocol")
            } else {
                val result = runCatching {
                    withTimeoutOrNull(connectTimeoutMs.coerceAtMost(5_000L)) {
                        transport.connect(peer.toIrohAddress()).close()
                    } ?: throw SyncException("timeout")
                }
                DeviceCheck(device, reachable = result.isSuccess, failure = result.exceptionOrNull()?.message)
            }
        }
        return LanCheck(
            listening = listening,
            port = port,
            announcedAt = announcedAt,
            announcedReachable = announcedReachable,
            devices = deviceChecks,
            problems = problems.value
        )
    }

    /**
     * Joins [invitation] and triggers immediate connection attempts using its owner address and
     * any locally discovered peers.
     */
    override suspend fun join(invitation: Invitation) {
        engine.join(invitation)
        invitation.addresses[IrohTransport.NAME]?.let { address -> mutex.withLock { owners[invitation.documentId] = address } }
        mutex.withLock { probedTags.clear() }
        if (job != null) connect(missingOnly = true)
    }

    /** Refreshes local discovery and transport paths after network changes and reconnects missing peers. */
    override suspend fun refresh(networkChanged: Boolean) {
        if (job == null) return
        if (networkChanged) transport.networkChanged()
        if (discovery?.refresh() == true || networkChanged) announce()
        publish()
        connect(missingOnly = true)
    }

    /** Stops connections and the transport without closing the caller-owned [discovery]. */
    override suspend fun stop() {
        job?.cancel()
        job = null
        mutex.withLock {
            connections.values.forEach { it.job.cancel() }
            connections.clear()
            localAnnouncements.clear()
            selfAnnouncement = null
            peerFailures.clear()
            probedTags.clear()
            devicesState.value = emptyList()
        }
        engine.publishAddress(IrohTransport.NAME, null)
        transport.close()
    }

    /** Reports relays reached, direct address kinds, and connection measurements. */
    override suspend fun report(): NetworkReport {
        val parts = transport.currentAddress()?.split(' ')?.drop(1).orEmpty()
        val relays = parts.filter { "://" in it }
        val kinds = parts.filter { "://" !in it }.map(::addressKind)
            .groupingBy { it }.eachCount().map { (kind, count) -> if (count > 1) "$kind ×$count" else kind }
        return NetworkReport(relays, kinds, measured.all.value)
    }

    private suspend fun onDiscoveredServices(announcements: List<LocalPeerAnnouncement>) {
        val myEndpoint = transport.id
        val self = announcements.firstOrNull { myEndpoint != null && it.endpointId == myEndpoint }
        val others = announcements.filter { myEndpoint == null || it.endpointId != myEndpoint }
            .associateBy { it.endpointId }

        val toRemove: List<String>
        val toAdd: List<LocalPeerAnnouncement>
        val jobsToCancel: List<Job>
        val knownAddresses = engine.addresses.value
        mutex.withLock {
            selfAnnouncement = self
            toRemove = localAnnouncements.keys.filter { it !in others }
            toAdd = others.values.filter { incoming ->
                incoming.wireVersion in MIN_WIRE_VERSION..WIRE_VERSION &&
                    localAnnouncements[incoming.endpointId] != incoming
            }
            val changedIds = others.entries.mapNotNullTo(HashSet()) { (id, peer) ->
                val previous = localAnnouncements[id] ?: return@mapNotNullTo null
                id.takeIf { previous.toIrohAddress() != peer.toIrohAddress() }
            }
            val staleKeys = connections.keys.filter { (peerKey, _) ->
                if (peerKey in changedIds) return@filter true
                val mapped = endpointToDevice.entries.firstOrNull { it.key in changedIds && it.value == peerKey }
                if (mapped != null) return@filter true
                val knownEndpoint = knownAddresses[peerKey]?.get(IrohTransport.NAME)?.address?.substringBefore(' ')
                knownEndpoint != null && knownEndpoint in changedIds
            }
            jobsToCancel = staleKeys.mapNotNull { connections.remove(it)?.job }
            toRemove.forEach {
                localAnnouncements.remove(it)
                peerFailures.remove(it)
                probedTags.keys.removeAll { key -> key.first == it }
            }
            others.forEach { (id, peer) ->
                if (localAnnouncements[id]?.toIrohAddress() != peer.toIrohAddress()) {
                    probedTags.keys.removeAll { key -> key.first == id }
                }
                localAnnouncements[id] = peer
            }
            recomputeDevicesLocked()
        }
        jobsToCancel.forEach { it.cancel() }
        for (id in toRemove) transport.removeLocalPeer(id)
        for (peer in toAdd) transport.addLocalPeer(peer.toIrohAddress())
        if (toAdd.isNotEmpty()) connect(missingOnly = true)
    }

    private suspend fun publish() {
        val address = transport.currentAddress() ?: return
        val parts = address.split(' ')
        val relays = parts.drop(1).filter { "://" in it }
        engine.publishAddress(IrohTransport.NAME, if (relays.isEmpty()) address else (parts.take(1) + relays).joinToString(" "))
    }

    private suspend fun connect(missingOnly: Boolean) {
        val me = engine.device
        val myEndpoint = transport.id
        val connected = engine.peers.value.mapTo(HashSet()) { it.documentId to it.device }
        val connectedDocuments = engine.peers.value.mapTo(HashSet()) { it.documentId }
        val addresses = engine.addresses.value
        val (ownersSnapshot, localSnapshot, mappedSnapshot, probedSnapshot) = mutex.withLock {
            Quad(owners.toMap(), localAnnouncements.toMap(), endpointToDevice.toMap(), probedTags.toMap())
        }
        for (access in engine.connectionAccesses()) {
            val documentId = access.documentId
            val key = access.keys.firstOrNull() ?: continue
            val membership = access.membership
            if (membership == null) {
                val owner = ownersSnapshot[documentId]
                if (owner != null && documentId !in connectedDocuments) {
                    open(owner.substringBefore(' '), owner, documentId, key, member = false)
                }
                if (documentId !in connectedDocuments) {
                    for (peer in localSnapshot.values) {
                        if (peer.wireVersion !in MIN_WIRE_VERSION..WIRE_VERSION) continue
                        if (probedSnapshot[peer.endpointId to documentId] == key.tag) continue
                        open(peer.endpointId, peer.toIrohAddress(), documentId, key, member = false, localEndpointId = peer.endpointId, keyTag = key.tag)
                    }
                }
                continue
            }
            if (membership.ended) continue
            val dialedLocalEndpoints = HashSet<String>()
            for (member in membership.members) {
                val device = member.device
                if (device == me || (documentId to device) in connected) continue
                val knownAddress = addresses[device]?.get(IrohTransport.NAME)?.address
                val knownEndpointId = knownAddress?.substringBefore(' ')
                    ?: mappedSnapshot.entries.firstOrNull { it.value == device }?.key
                val localPeer = knownEndpointId?.let { localSnapshot[it] }
                val address = localPeer?.takeIf { it.wireVersion in MIN_WIRE_VERSION..WIRE_VERSION }?.toIrohAddress()
                    ?: knownAddress?.takeIf { transport.hasRelays || hasDirectAddress(it) }
                    ?: continue
                if (!missingOnly && device < me) continue
                localPeer?.endpointId?.let { dialedLocalEndpoints.add(it) }
                open(device, address, documentId, key, member = true, localEndpointId = localPeer?.endpointId)
            }
            // Compatible local peers whose iroh endpoint identity has not yet been linked to a member device
            for (peer in localSnapshot.values) {
                if (peer.endpointId in dialedLocalEndpoints) continue
                if (peer.wireVersion !in MIN_WIRE_VERSION..WIRE_VERSION) continue
                val linkedDevice = mappedSnapshot[peer.endpointId]
                if (linkedDevice != null) {
                    if (linkedDevice == me || (documentId to linkedDevice) in connected) continue
                    if (membership.memberOf(linkedDevice) == null) continue
                }
                if (!missingOnly && myEndpoint != null && peer.endpointId < myEndpoint) continue
                if (probedSnapshot[peer.endpointId to documentId] == key.tag) continue
                open(peer.endpointId, peer.toIrohAddress(), documentId, key, member = false, localEndpointId = peer.endpointId, keyTag = key.tag)
            }
        }
    }

    private suspend fun open(
        peer: String,
        address: String,
        documentId: String,
        key: DocumentKey,
        member: Boolean = true,
        localEndpointId: String? = null,
        keyTag: String? = null
    ) {
        val id = peer to documentId
        var toCancel: Job? = null
        mutex.withLock {
            val existing = connections[id]
            if (existing != null && existing.job.isActive) {
                if (existing.address == address) return@withLock
                toCancel = existing.job
            }
            lateinit var launched: Job
            launched = scope.launch {
                val start = TimeSource.Monotonic.markNow()
                val measure = measured.start(ConnectionMeasure(peer, documentId, askedAt = currentTimeMillis()))
                fun elapsed() = start.elapsedNow().inWholeMilliseconds
                var error: String? = null
                val channel = withTimeoutOrNull(connectTimeoutMs) {
                    try {
                        transport.connect(address)
                    } catch (e: SyncException) {
                        error = e.message ?: "failed"
                        null
                    }
                }
                if (channel == null) {
                    val reason = error ?: "no answer within $connectTimeoutMs ms"
                    measured.update(measure) { it.with(closedMs = elapsed(), error = reason) }
                    if (localEndpointId != null && isActive) {
                        mutex.withLock {
                            val previous = peerFailures[localEndpointId]?.first ?: 0
                            peerFailures[localEndpointId] = (previous + 1) to reason
                            recomputeDevicesLocked()
                        }
                    }
                    withContext(NonCancellable) {
                        mutex.withLock {
                            if (connections[id]?.job === launched) connections.remove(id)
                        }
                    }
                    return@launch
                }
                if (localEndpointId != null) {
                    mutex.withLock {
                        peerFailures[localEndpointId] = 0 to null
                        recomputeDevicesLocked()
                    }
                }
                measured.update(measure) { it.with(openMs = elapsed()) }
                val iroh = channel as? IrohChannel
                var authorizedDevice: String? = null
                val link = engine.connect(channel, documentId, key)
                val authorization = launch {
                    val authorized = engine.peers.first { peers ->
                        peers.any { it.documentId == documentId && (it.device == peer || !member) }
                    }.first { it.documentId == documentId && (it.device == peer || !member) }
                    authorizedDevice = authorized.device
                    if (localEndpointId != null) {
                        mutex.withLock {
                            endpointToDevice[localEndpointId] = authorized.device
                            recomputeDevicesLocked()
                        }
                    }
                    measured.update(measure) { it.with(device = authorized.device, authorizedMs = elapsed()) }
                }
                val sampler = launch(IrohDispatcher) {
                    while (isActive) {
                        val stats = iroh?.stats()
                        measured.update(measure) {
                            it.with(directMs = it.directMs ?: elapsed().takeIf { stats?.isDirect == true }, stats = stats)
                        }
                        delay(if (elapsed() < FAST_SAMPLING_MS) FAST_SAMPLE_MS else SLOW_SAMPLE_MS)
                    }
                }
                try {
                    link.join()
                } finally {
                    authorization.cancel()
                    sampler.cancel()
                    val active = isActive
                    withContext(NonCancellable) {
                        if (authorizedDevice == null && localEndpointId != null && keyTag != null && active) {
                            mutex.withLock {
                                probedTags[localEndpointId to documentId] = keyTag
                            }
                        }
                        val stats = iroh?.stats()
                        measured.update(measure) { it.with(closedMs = elapsed(), stats = stats) }
                        mutex.withLock {
                            if (connections[id]?.job === launched) connections.remove(id)
                            if (localEndpointId != null) recomputeDevicesLocked()
                        }
                    }
                }
            }
            connections[id] = ActiveConnection(address, launched)
        }
        toCancel?.cancel()
    }

    private fun recomputeDevicesLocked() {
        val knownMembers = (engine.memberships.value.values + engine.spaceMemberships.value.values)
            .flatMap { it.members }
            .mapTo(HashSet()) { it.device }
        val knownAddresses = engine.addresses.value
        val connectedDevices = engine.peers.value.mapTo(HashSet()) { it.device }
        devicesState.value = localAnnouncements.values.sortedBy { it.name.lowercase() }.map { peer ->
            val incompatible = peer.wireVersion !in MIN_WIRE_VERSION..WIRE_VERSION
            val mappedDevice = endpointToDevice[peer.endpointId]
                ?: knownAddresses.entries.firstOrNull { (_, map) ->
                    map[IrohTransport.NAME]?.address?.substringBefore(' ') == peer.endpointId
                }?.key
            val shared = mappedDevice != null && mappedDevice in knownMembers
            val isConnected = mappedDevice != null && mappedDevice in connectedDevices
            val (failures, failure) = peerFailures[peer.endpointId] ?: (0 to null)
            LanDevice(
                id = mappedDevice ?: peer.endpointId,
                name = peer.name,
                address = formatSocket(peer),
                shared = shared,
                otherVersion = incompatible,
                connected = isConnected,
                failures = if (isConnected) 0 else failures,
                failure = if (isConnected) null else failure,
                found = true
            )
        }
    }

    private fun formatSocket(peer: LocalPeerAnnouncement): String =
        if (':' in peer.host && !peer.host.startsWith('[')) "[${peer.host}]:${peer.port}" else "${peer.host}:${peer.port}"

    private fun hasDirectAddress(address: String): Boolean =
        address.split(' ').drop(1).any { it.isNotEmpty() && "://" !in it }

    private data class Quad<A, B, C, D>(val a: A, val b: B, val c: C, val d: D)

    internal companion object {
        const val DEBOUNCE_MS = 200L

        private val EMPTY_PROBLEMS: StateFlow<List<DiscoveryProblem>> = MutableStateFlow(emptyList())

        /**
         * The kind of a direct address (`ip:port`, `[ipv6]:port`): IPv4 or IPv6, private (a local
         * network, the shared addresses of a carrier, link-local) or public. Never the address.
         */
        fun addressKind(address: String): String {
            val host = if (address.startsWith('[')) address.substringAfter('[').substringBefore(']') else address.substringBeforeLast(':')
            if (':' in host) {
                if (host.startsWith("::")) return "IPv6 private"
                val first = host.substringBefore(':').toIntOrNull(16) ?: return "IPv6"
                val private = first and 0xffc0 == 0xfe80 || first and 0xfe00 == 0xfc00
                return if (private) "IPv6 private" else "IPv6 public"
            }
            val bytes = host.split('.').mapNotNull { it.toIntOrNull() }
            if (bytes.size != 4) return "other"
            val (a, b) = bytes
            val private = a == 10 || a == 127 || (a == 172 && b in 16..31) || (a == 192 && b == 168) ||
                (a == 100 && b in 64..127) || (a == 169 && b == 254)
            return if (private) "IPv4 private" else "IPv4 public"
        }

        const val FAST_SAMPLE_MS = 250L
        const val FAST_SAMPLING_MS = 30_000L
        const val SLOW_SAMPLE_MS = 5_000L
    }
}
