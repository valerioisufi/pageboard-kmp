package io.github.valerioisufi.pageboard.sync

import io.github.valerioisufi.pageboard.model.Stamp
import io.github.valerioisufi.pageboard.model.change.Operation
import io.github.valerioisufi.pageboard.model.change.OperationId
import io.github.valerioisufi.pageboard.store.OpenDocument
import io.github.valerioisufi.pageboard.store.space.CatalogOperation
import io.github.valerioisufi.pageboard.store.space.SpaceLibrary
import io.github.valerioisufi.pageboard.sync.protocol.Membership
import io.github.valerioisufi.pageboard.sync.protocol.OperationProof
import io.github.valerioisufi.pageboard.sync.protocol.SyncException
import io.github.valerioisufi.pageboard.model.StrokeModeller
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

/** An operation received with the proof of its author (checked once the membership names it). */
internal class Received(val operation: Operation, val proof: OperationProof)

/**
 * What a device takes from the others, whatever brings it (GRASP Pure Fabrication, High Cohesion;
 * see `docs/plans/store-and-forward-relay.md`, "One intake for every source"): it decides what is
 * taken, what waits and why, and what is refused, and keeps what is taken. The reaction stays with
 * the source: a connection is closed on a refusal (a [SyncException]) and keeps what waits; a store
 * drops the record and keeps its place.
 *
 * @param refuse keeps changes refused, to be told (see [RefusedChanges]).
 * @param forgetClockRefusals forgets the refusals of a clock ahead of the replicas taken since.
 */
internal class Intake(
    private val sharing: DocumentSharing,
    private val spaces: SpaceLibrary?,
    private val spaceSharing: SpaceSharing?,
    private val strokeModeller: StrokeModeller,
    private val replica: suspend () -> String,
    private val isAhead: (Stamp) -> Boolean,
    private val refuse: suspend (String, RefusedChanges.Reason, List<OperationId>) -> Unit,
    private val forgetClockRefusals: suspend (String, Set<String>) -> Unit
) {
    /**
     * Operations of a document sorted by what the memberships of its accesses say: the ones of a
     * known device ([known]), the ones waiting for their membership ([waiting]), and whether some
     * of them are of a device not known yet ([unknownDevice]: its membership may be asked for).
     */
    class Sorted(val union: UnionMembership, val known: List<Received>, val waiting: List<Received>, val unknownDevice: Boolean)

    /**
     * [operations] of [documentId] sorted: of a device this one does not know yet (admitted
     * meanwhile) they wait until the membership comes; of a replica the accesses name for different
     * devices they wait, never taken as either. `null` without a membership of the document.
     */
    suspend fun sort(documentId: String, operations: List<Received>): Sorted? {
        // The operations of the devices that may change the document only: the members of any of
        // its accesses (its own sharing, the shared folders it is in, see UnionMembership)
        val union = sharing.unionOf(documentId) ?: return null
        val (known, waiting) = operations.partition { union.knows(it.operation.id.replica) && !union.disagreesOn(it.operation.id.replica) }
        return Sorted(union, known, waiting, waiting.any { !union.knows(it.operation.id.replica) })
    }

    /**
     * The operations of [sorted] that are taken, checked and kept with their proofs (in [open],
     * remembered by [remember]): signed by the device of their replica, of a replica an access lets
     * write them (the others refused, kept to be told), stamped at most an hour ahead and carrying
     * no stamp after their own. The caller applies them in order.
     *
     * @param onClockAhead called before the refusal of an operation stamped ahead of the clock here.
     * @throws SyncException when one is not signed by the device of its replica, or is stamped ahead
     *   or carries stamps after its own: nothing of them is kept.
     */
    suspend fun take(
        documentId: String,
        sorted: Sorted,
        open: OpenDocument,
        remember: suspend (Map<OperationId, OperationProof>) -> Unit,
        onClockAhead: () -> Unit = {}
    ): List<Operation> {
        val membership = sorted.union
        // Signed by the device of its replica, wherever it comes from
        for (received in sorted.known) {
            val id = received.operation.id
            val author = membership.deviceOf(id.replica)
            if (author == null || !received.proof.isBy(author, documentId, id.replica, id.sequence)) {
                throw SyncException("An operation not signed by the device of ${id.replica}")
            }
        }
        // Of a replica no access lets write them (any more): left out, and kept to be told
        val (allowed, notAllowed) = sorted.known.partition { membership.mayWrite(it.operation.id.replica, it.operation.id.sequence) }
        if (notAllowed.isNotEmpty()) refuse(documentId, RefusedChanges.Reason.NOT_ALLOWED, notAllowed.map { it.operation.id })
        if (allowed.isEmpty()) return emptyList()
        // Stamped by its replica, at most an hour ahead of the clock here, carrying no stamp after
        // its own: refused, before anything of them is kept
        val refused = open.edit { session -> allowed.firstOrNull { !session.admits(it.operation) } }
        if (refused != null) {
            val id = refused.operation.id
            if (isAhead(refused.operation.stamp)) {
                refuse(documentId, RefusedChanges.Reason.CLOCK_AHEAD, listOf(id))
                onClockAhead()
            }
            throw SyncException("An operation ${id.replica}/${id.sequence} stamped ${refused.operation.stamp}, ahead or carrying stamps after its own")
        }
        // Kept to give them on, as they came
        val mine = replica()
        val proofs = allowed.filter { it.operation.id.replica != mine }.associate { it.operation.id to it.proof }
        if (proofs.isNotEmpty()) {
            remember(proofs)
            open.saveProofs(proofs.mapValues { it.value.encode() })
        }
        val accepted = allowed.map { it.operation }
        forgetClockRefusals(documentId, accepted.mapTo(mutableSetOf()) { it.id.replica })
        // Prepared first, at the same time (e.g. the strokes modeled again: slow), so that the
        // document waits less
        coroutineScope {
            for (operation in accepted) launch { operation.change.prepare(strokeModeller) }
        }
        return accepted
    }

    /**
     * Takes the changes of the catalog of [spaceId] waiting in [pending] that follow the ones
     * applied (of the members of [membership]: the others wait for it), checked first: signed by
     * the device of their replica as its role allows, and admitted by the catalog (stamps, bounds);
     * they are kept with their proofs and applied, and returned. The ones applied already leave
     * [pending].
     *
     * @param onClockAhead called before the refusal of a change stamped ahead of the clock here.
     * @throws SyncException when one is not admitted, before anything of the batch is applied.
     */
    suspend fun takeCatalog(
        spaceId: String,
        membership: Membership,
        pending: MutableList<Pair<CatalogOperation, OperationProof>>,
        onClockAhead: () -> Unit = {}
    ): List<CatalogOperation> {
        val library = spaces ?: return emptyList()
        val spaceSharing = spaceSharing ?: return emptyList()
        val next = mutableMapOf<String, Long>()
        val batch = mutableListOf<Pair<CatalogOperation, OperationProof>>()
        var progress = true
        while (progress) {
            progress = false
            val iterator = pending.iterator()
            while (iterator.hasNext()) {
                val item = iterator.next()
                val id = item.first.id
                if (!membership.knows(id.replica)) continue
                val last = next.getOrPut(id.replica) { library.lastApplied(spaceId, id.replica) }
                when {
                    id.sequence <= last -> iterator.remove()
                    id.sequence == last + 1 -> {
                        if (!spaceSharing.admitsChange(spaceId, item.first, item.second)) {
                            refuse(spaceId, RefusedChanges.Reason.NOT_ADMITTED, listOf(id))
                            throw SyncException("A change of a folder not admitted")
                        }
                        if (!library.admits(spaceId, item.first)) {
                            val ahead = isAhead(item.first.stamp)
                            refuse(spaceId, if (ahead) RefusedChanges.Reason.CLOCK_AHEAD else RefusedChanges.Reason.NOT_ADMITTED, listOf(id))
                            if (ahead) onClockAhead()
                            throw SyncException("A change of a folder not admitted")
                        }
                        batch += item
                        next[id.replica] = id.sequence
                        iterator.remove()
                        progress = true
                    }
                }
            }
        }
        if (batch.isEmpty()) return emptyList()
        library.saveProofs(spaceId, batch.associate { it.first.id to it.second.encode() })
        val operations = batch.map { it.first }
        library.receive(spaceId, operations)
        forgetClockRefusals(spaceId, operations.mapTo(mutableSetOf()) { it.id.replica })
        return operations
    }

    /**
     * Whether [giver] may give the document [documentId] to a device without it: its owner, or, in
     * a shared folder, the device that brought it into the folder (see [SpaceSharing.mayGive]).
     */
    suspend fun mayGive(documentId: String, giver: String): Boolean {
        val access = sharing.accessOf(documentId) ?: return false
        // Any access: the owner of its own sharing, or of a shared folder it is in, or its giver there
        if (access.own?.owner == giver) return true
        val spaceSharing = spaceSharing ?: return false
        return access.spaces.any { state -> state.space?.let { spaceSharing.mayGive(it, documentId, giver) } == true }
    }

    /**
     * What [sender] says it has of [documentId] through the access [via]: taken for [sender] only
     * (what it says of the others is not taken: they say it themselves), merged with what is known.
     */
    suspend fun versionsOf(documentId: String, via: String?, sender: String, versions: Map<String, Map<String, Long>>) {
        versions[sender]?.let { sharing.recordVersions(documentId, via, mapOf(sender to it)) }
    }
}
