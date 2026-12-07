package io.github.valerioisufi.pageboard.sync

import dev.whyoleg.cryptography.random.CryptographyRandom
import io.github.valerioisufi.pageboard.model.change.Operation
import io.github.valerioisufi.pageboard.model.change.OperationId
import io.github.valerioisufi.pageboard.platform.Sha256
import io.github.valerioisufi.pageboard.platform.currentTimeMillis
import io.github.valerioisufi.pageboard.store.OpenDocument
import io.github.valerioisufi.pageboard.store.OpenDocuments
import io.github.valerioisufi.pageboard.store.space.CatalogItemKind
import io.github.valerioisufi.pageboard.store.space.CatalogOperation
import io.github.valerioisufi.pageboard.store.space.SpaceLibrary
import io.github.valerioisufi.pageboard.sync.protocol.DeviceIdentity
import io.github.valerioisufi.pageboard.sync.protocol.DocumentKey
import io.github.valerioisufi.pageboard.sync.protocol.MailboxKey
import io.github.valerioisufi.pageboard.sync.protocol.Membership
import io.github.valerioisufi.pageboard.sync.protocol.MembershipKind
import io.github.valerioisufi.pageboard.sync.protocol.OperationProof
import io.github.valerioisufi.pageboard.sync.protocol.OperationSeal
import io.github.valerioisufi.pageboard.sync.protocol.Permission
import io.github.valerioisufi.pageboard.sync.protocol.Placement
import io.github.valerioisufi.pageboard.sync.protocol.RecordPlace
import io.github.valerioisufi.pageboard.sync.protocol.RecordSeal
import io.github.valerioisufi.pageboard.sync.protocol.SealedOperation
import io.github.valerioisufi.pageboard.sync.protocol.SignedVersions
import io.github.valerioisufi.pageboard.sync.protocol.SignedSnapshot
import io.github.valerioisufi.pageboard.model.change.snapshot
import io.github.valerioisufi.pageboard.sync.protocol.Versions
import io.github.valerioisufi.pageboard.sync.protocol.SyncException
import io.github.valerioisufi.pageboard.sync.protocol.mailbox
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The visits of this device to a store of the changes kept for the devices offline (GRASP
 * Controller, see `docs/plans/store-and-forward-relay.md`): for each access this device is in (a
 * document shared on its own, a shared folder), it reads the mailbox of the current epoch and of
 * the one before, takes what it finds through the [Intake] as the messages of a connection of that
 * access, keeps the positions of what waits to read them again, and leaves what the members not
 * connected may lack.
 *
 * What a record holds may have been left by any holder of the key, or made by the store: a record
 * that does not open or check is dropped and counted, never the mailbox; the store not keeping to
 * its protocol ends the visit (a [SyncException]).
 */
internal class MailboxSync(private val host: Host, private val cursors: MailboxCursors) {

    /** What the engine gives the visits. */
    interface Host {
        val identity: DeviceIdentity
        val sharing: DocumentSharing
        val spaceSharing: SpaceSharing?
        val spaces: SpaceLibrary?
        val intake: Intake
        val documents: OpenDocuments

        suspend fun replica(): String

        suspend fun formerReplicas(): Set<String>

        /** The document [documentId] opened to receive operations, `null` when it is not here. */
        suspend fun receiving(documentId: String): ReceivingDocument?

        /** The membership of the access [sharingId] (of a shared folder when [space]) was adopted: followed as from a connection. */
        suspend fun membershipAdopted(sharingId: String, space: Boolean)

        /** Changes of the catalog of [spaceId] were taken: the folder followed, the members connected told. */
        suspend fun catalogTaken(spaceId: String, operations: List<CatalogOperation>)

        /** The membership of another access of [documentId] was learned: given on to the connections of the document. */
        suspend fun accessMembershipLearned(documentId: String, message: AccessMembership)

        /** The devices connected to this one about [sharingId] through its own access (a shared folder's when [space]). */
        suspend fun connectedDevices(sharingId: String, space: Boolean): Set<String>

        suspend fun isAnchored(documentId: String, via: String?, membership: Membership, owner: String, placement: Placement?): Boolean

        /** Keeps the document of [snapshot], given through the store, when it is not here: `false` when it is. */
        suspend fun adopt(snapshot: io.github.valerioisufi.pageboard.model.change.DocumentSnapshot, base: Map<String, Long>): Boolean

        /** Removes from the log of [documentId] the operations every member has, as they said (a connection's `compact`). */
        suspend fun compact(documentId: String)
    }

    /** A document open to receive the operations of a visit: [apply] applies the ones that follow and gives back the others; [release] closes it. */
    class ReceivingDocument(
        val open: OpenDocument,
        val remember: suspend (Map<OperationId, OperationProof>) -> Unit,
        val apply: suspend (List<Operation>) -> List<Operation>,
        val release: suspend () -> Unit
    )

    /** An access of this device: a document shared on its own, or a shared folder ([space]). */
    private class Access(val sharingId: String, val space: Boolean, val state: SharingState, val membership: Membership) {
        /** Its mailboxes read: of the current epoch first, then recent previous ones. */
        val boxes: List<Box> = state.keys.sortedByDescending { it.epoch }.take(4).mapIndexedNotNull { index, epoch ->
            epoch.documentKey?.let { Box(this, epoch.epoch, it, current = index == 0) }
        }
    }

    /** The mailbox of [access] at [epoch], of its [key]. */
    private class Box(val access: Access, val epoch: Int, val key: DocumentKey, val current: Boolean) {
        val mailbox: MailboxKey = access.state.mailboxForEpoch(epoch) ?: key.mailbox()
        val seal = RecordSeal(mailbox)
        val id: String get() = mailbox.id
        val capability: ByteArray = mailbox.capability
    }

    /** What an entry gave: whether it waits, how many changes were refused, how many taken. */
    private class Outcome(val waiting: Boolean = false, val refused: Int = 0, val taken: Int = 0) {
        companion object {
            val NOTHING = Outcome()
            val WAITS = Outcome(waiting = true)
            val REFUSED = Outcome(refused = 1)
        }
    }

    /** An entry that waits, to be tried again at the end of the visit, then read again from its record at the next one. */
    private class Waiting(val box: Box, val positions: List<Long>, val slot: String?, val entry: MailboxEntry)

    /** What the visits found of an access (see [statusOf]). */
    private class Found {
        var leftFor: Set<String> = emptySet()
        var missed = false
        var full = false
        var refused = 0
        var taken = 0
        var visitedAt = 0L
    }

    /** Whether the operations of the authors not in an access are left there (`false` in a test only, to see that nothing else carries them). */
    var relays: Boolean = true

    private val visiting = Mutex()

    /** The parts of the entries larger than a record read in this visit, by mailbox and entry. */
    private val parts = mutableMapOf<Pair<String, String>, Parts>()

    /** The entries put together in this visit that wait, with the positions of their parts. */
    private val assembled = mutableListOf<Waiting>()

    private class Parts(val count: Int) {
        val bytes = arrayOfNulls<ByteArray>(count)
        val positions = mutableSetOf<Long>()
        var size = 0L
        var done = false
    }
    private val found = mutableMapOf<String, Found>()
    private val foundLock = Mutex()

    /** The cursors of this visit, by mailbox. */
    private var working = mutableMapOf<String, MailboxCursor>()

    private val device: String get() = host.identity.publicKey

    /** One visit to [store] (see the class); one at a time. */
    suspend fun visit(store: MailboxStore): MailboxVisit = visiting.withLock {
        host.replica()
        working = cursors.load().toMutableMap()
        parts.clear()
        assembled.clear()
        var read = 0
        var left = 0
        var refused = 0
        var taken = 0
        val waiting = mutableListOf<Waiting>()
        val touched = mutableMapOf<String, Found>()
        fun foundOf(box: Box) = touched.getOrPut(box.access.sharingId) { Found() }
        val boxesRead = mutableSetOf<String>()
        val fetched = mutableListOf<Box>()
        val session = store.open()
        try {
            // What was missed, every mailbox (looping if an MlsCommitEntry unlocks newer epoch boxes)
            var moreBoxes = true
            while (moreBoxes) {
                moreBoxes = false
                for (access in accesses()) for (box in access.boxes) {
                    if (!boxesRead.add(box.id)) continue
                    moreBoxes = true
                    val result = fetch(session, box, waiting)
                    fetched += box
                    read += result.read
                    refused += result.refused
                    taken += result.taken
                    foundOf(box).let {
                        it.refused += result.refused
                        it.taken += result.taken
                        if (result.missed) it.missed = true
                    }
                }
            }
            // What waits, once everything is read: a membership read later lets operations in
            var progress = true
            var rounds = 0
            while (progress && waiting.isNotEmpty() && rounds++ < MAX_ROUNDS) {
                progress = false
                val iterator = waiting.iterator()
                while (iterator.hasNext()) {
                    val item = iterator.next()
                    val outcome = take(item.box, item.positions.last(), item.slot, item.entry)
                    refused += outcome.refused
                    taken += outcome.taken
                    foundOf(item.box).let {
                        it.refused += outcome.refused
                        it.taken += outcome.taken
                    }
                    if (!outcome.waiting) {
                        iterator.remove()
                        progress = true
                    }
                }
                if (assembled.isNotEmpty()) {
                    waiting += assembled
                    assembled.clear()
                    progress = true
                }
            }
            // What still waits is read again at the next visit, from its record
            for (box in fetched) update(box) { it.copy(rereads = rereadsOf(box, waiting)) }
            // What the members not connected may lack, the accesses as they are now
            for (access in accesses()) {
                val box = access.boxes.firstOrNull() ?: continue
                val result = leave(session, access, box)
                left += result.left
                foundOf(box).let {
                    it.leftFor = result.leftFor
                    it.full = result.full
                }
            }
        } finally {
            try {
                session.close()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Lost: nothing more to say to it
            }
            // The mailboxes of the accesses left are forgotten with them
            val kept = accesses().flatMap { access -> access.boxes.map { it.id } }.toSet() + boxesRead
            working.keys.retainAll(kept)
            cursors.save(working)
            val now = currentTimeMillis()
            foundLock.withLock {
                for ((sharingId, visit) in touched) {
                    val before = found.getOrPut(sharingId) { Found() }
                    before.leftFor = visit.leftFor
                    before.missed = visit.missed
                    before.full = visit.full
                    before.refused += visit.refused
                    before.taken += visit.taken
                    before.visitedAt = now
                }
            }
        }
        MailboxVisit(boxesRead.size, read, left, refused, taken, waiting.size, touched.values.flatMapTo(HashSet()) { it.leftFor }.size)
    }

    /** What the visits found of an access (see [statusOf]). */
    suspend fun activeMailboxIds(): Set<String> =
        accesses().flatMap { access -> access.boxes.map { it.id } }.toSet()

    /** What the visits found of the document or the shared folder [itemId] (with the folders around a document), `null` before any. */
    suspend fun statusOf(itemId: String): MailboxStatus? {
        val accesses = accesses()
        val document = host.sharing.accessOf(itemId)
        val ids = buildSet {
            add(itemId)
            document?.spaces?.mapNotNullTo(this) { it.space }
        }
        val states = foundLock.withLock { ids.mapNotNull { found[it] } }
        if (states.isEmpty()) return null
        val newKey = accesses.any { it.sharingId in ids && it.membership.epoch > it.state.epoch }
        return MailboxStatus(
            itemId,
            leftFor = states.flatMapTo(mutableSetOf()) { it.leftFor },
            newKeyMissing = newKey,
            missed = states.any { it.missed },
            full = states.any { it.full },
            refused = states.sumOf { it.refused },
            taken = states.sumOf { it.taken },
            visitedAt = states.maxOf { it.visitedAt }
        )
    }

    /** The accesses of this device now: its memberships, not ended, keys known. */
    private suspend fun accesses(): List<Access> = buildList {
        fun add(sharingId: String, space: Boolean, state: SharingState) {
            if (state.closed || state.keys.isEmpty()) return
            val membership = state.members ?: return
            if (membership.ended || membership.memberOf(device) == null) return
            add(Access(sharingId, space, state, membership))
        }
        for ((id, access) in host.sharing.allAccesses()) access.own?.let { add(id, false, it) }
        val library = host.spaces
        val spaces = host.spaceSharing?.spaces
        if (library != null && spaces != null) {
            for ((id, access) in spaces.allAccesses()) if (library.has(id)) access.own?.let { add(id, true, it) }
        }
    }

    /** The reader of [box] (16 bytes), `null` when the one kept is not one (made again then). */
    private fun readerOf(box: Box): ByteArray? {
        val hex = cursorOf(box).reader
        val bytes = hex.takeIf { it.length == READER_SIZE * 2 }?.chunked(2)?.map { it.toIntOrNull(16)?.toByte() ?: return null }?.toByteArray()
        if (bytes != null) return bytes
        update(box) { it.copy(reader = randomReader()) }
        return readerOf(box)
    }

    private fun cursorOf(box: Box): MailboxCursor = working[box.id] ?: MailboxCursor(reader = randomReader()).also { working[box.id] = it }

    private fun update(box: Box, transform: (MailboxCursor) -> MailboxCursor) {
        working[box.id] = transform(cursorOf(box))
    }

    // ==========================================================
    // Fetching
    // ==========================================================

    private class Fetched(val read: Int, val refused: Int, val taken: Int, val missed: Boolean)

    /** Reads the mailbox of [box] after its cursor (and what waits there), the entries that wait added to [waiting]. */
    private suspend fun fetch(session: MailboxSession, box: Box, waiting: MutableList<Waiting>): Fetched {
        val cursor = cursorOf(box)
        val rereads = cursor.rereads.toSet()
        var after = minOf(cursor.read, (rereads.minOrNull() ?: Long.MAX_VALUE) - 1).coerceAtLeast(0)
        var read = 0
        var refused = 0
        var taken = 0
        var missed = false
        var fetches = 0
        while (fetches++ < MAX_FETCHES) {
            val answer = session.fetch(box.capability, after, MAX_FETCH_BYTES)
            check(answer, after)
            if (cursor.read > 0 && answer.oldest > cursor.read + 1) missed = true
            if (answer.records.isEmpty()) break
            // Decode page records first so MLS commits and membership updates run before data operations
            val decoded = mutableListOf<Triple<StoredRecord, MailboxEntry, Int>>()
            for (record in answer.records.sortedWith(compareBy<StoredRecord> { it.slot == null }.thenBy { it.position })) {
                if (record.position <= cursor.read && record.position !in rereads) continue
                read++
                val entries = openRecord(box, record)
                if (entries == null) {
                    refused++
                    continue
                }
                entries.forEachIndexed { index, entry -> decoded += Triple(record, entry, index) }
            }
            decoded.sortWith(
                compareBy<Triple<StoredRecord, MailboxEntry, Int>> { (_, entry, _) ->
                    when (entry) {
                        is MlsCommitEntry -> 0
                        is MembershipEntry, is AccessMembershipEntry -> 1
                        else -> 2
                    }
                }.thenBy { (_, entry, _) -> (entry as? MlsCommitEntry)?.fromEpoch ?: 0 }
                    .thenBy { (record, _, _) -> record.position }
                    .thenBy { (_, _, index) -> index }
            )
            for ((record, entry, _) in decoded) {
                val outcome = take(box, record.position, record.slot, entry)
                refused += outcome.refused
                taken += outcome.taken
                if (outcome.waiting && waiting.size < MAX_WAITING) waiting += Waiting(box, listOf(record.position), record.slot, entry)
                // An entry put together from its parts, waiting: read again with all of them
                if (assembled.isNotEmpty() && waiting.size < MAX_WAITING) waiting += assembled
                assembled.clear()
            }
            after = maxOf(after, answer.records.maxOf { it.position })
            if (after >= answer.latest) break
        }
        // What waits is read again at the next visit (kept now: a visit ending early loses nothing)
        val again = rereadsOf(box, waiting)
        update(box) { it.copy(read = maxOf(it.read, after), rereads = again) }
        // Hold ack at 0 until every expected active member has announced in current boxes (or when a
        // previous epoch box carries an MLS commit needed by offline members) so early readers do
        // not sweep records before newly admitted/unlocked or migrating offline members arrive.
        val holdCommit = !box.current && mlsCommitMark(box.epoch) in cursorOf(box).slots
        val holdAck = holdCommit || (box.current && box.access.membership.members.any { member ->
            member.device != device && versionsSlot(member.device) !in cursorOf(box).slots
        })
        val upTo = when {
            holdAck -> 0L
            again.isEmpty() -> cursorOf(box).read
            else -> again.first() - 1
        }
        // Do not ack after processing our own removal or ended sharing (server policy already dropped us)
        val activeMembership = sharingOf(box.access.space)?.membershipOf(box.access.sharingId, null)
        val stillMember = activeMembership != null && !activeMembership.ended && activeMembership.memberOf(device) != null
        if (stillMember) {
            readerOf(box)?.let { reader ->
                val auth = MailboxAuth.signAck(host.identity, box.capability, reader, upTo)
                session.ack(box.capability, reader, upTo, auth, minReaders = activeMembership.members.size)
                update(box) { it.copy(acknowledged = upTo) }
            }
        }
        return Fetched(read, refused, taken, missed)
    }

    /** The positions of the records of [box] whose entries wait, the newest [MAX_REREADS]. */
    private fun rereadsOf(box: Box, waiting: List<Waiting>): List<Long> =
        waiting.filter { it.box === box }.flatMap { it.positions }.distinct().sorted().takeLast(MAX_REREADS)

    /** The answer of a store held to what was asked: positions after [after], in its bounds; the session ends otherwise. */
    private fun check(answer: FetchedRecords, after: Long) {
        var size = 0L
        val positions = HashSet<Long>()
        for (record in answer.records) {
            if (record.position <= after || !positions.add(record.position) || record.position > answer.latest) {
                throw SyncException("A store answering records it was not asked for")
            }
            if (record.bytes.size > RecordSeal.MAX_RECORD) throw SyncException("A record larger than a record")
            if (record.slot != null && !isSlotId(record.slot)) throw SyncException("A slot not of the protocol")
            size += record.bytes.size
        }
        if (size > MAX_FETCH_BYTES) throw SyncException("A store answering more than asked")
    }

    private fun isSlotId(slot: String): Boolean = slot.length == 64 && slot.all { it in '0'..'9' || it in 'a'..'f' }

    /** The entries of [record], `null` when it does not open (of another mailbox, place or version, changed, invented) or is not understood. */
    private fun openRecord(box: Box, record: StoredRecord): List<MailboxEntry>? = try {
        val place = record.slot?.let { RecordPlace.Slot(it) } ?: RecordPlace.Log
        val entries = MailboxCodec.decode(box.seal.open(place, record.bytes)).entries
        // A slot holds one entry, of the kind of the slot
        if (record.slot != null && entries.size != 1) null else entries
    } catch (_: SyncException) {
        null
    }

    /** Takes [entry] of the mailbox of [box] (from the slot [slot], `null` for its log) as the message of a connection of its access would be. */
    private suspend fun take(box: Box, position: Long, slot: String?, entry: MailboxEntry): Outcome {
        val inSlot = slot != null
        return when (entry) {
            is OperationsEntry -> if (inSlot) Outcome.REFUSED else takeOperations(box, entry)
            is CatalogEntry -> if (inSlot) Outcome.REFUSED else takeCatalog(box, entry)
            is MembershipEntry -> if (slot != box.mailbox.slot(MEMBERSHIP_SLOT)) Outcome.REFUSED else takeMembership(box, entry)
            is MlsCommitEntry -> if (inSlot) Outcome.REFUSED else takeMlsCommit(box, entry)
            is AccessMembershipEntry -> if (slot == null) Outcome.REFUSED else takeAccessMembership(box, slot, entry)
            // Taken in later phases (docs/plans/store-and-forward-relay.md): left as they are
            is VersionsEntry -> if (slot == null) Outcome.REFUSED else takeVersions(box, slot, entry)
            is SnapshotEntry -> if (inSlot) Outcome.REFUSED else takeSnapshot(box, entry)
            is PartEntry -> if (inSlot) Outcome.REFUSED else takePart(box, position, entry)
        }
    }

    private suspend fun takeOperations(box: Box, entry: OperationsEntry): Outcome {
        val access = box.access
        val documentId = entry.documentId
        if (!access.space && documentId != access.sharingId) return Outcome.REFUSED
        val via = if (access.space) access.sharingId else null
        // Sealed with the key this access gives the document, as on its connections
        val seal = OperationSeal(if (access.space) box.key.forDocument(documentId) else box.key)
        var refused = 0
        val received = entry.operations.mapNotNull { sealed ->
            try {
                val proof = seal.open(sealed)
                val operation = SyncCodec.decodeOperation(proof.content)
                if (operation.id.replica != sealed.replica || operation.id.sequence != sealed.sequence) null else Received(operation, proof)
            } catch (_: SyncException) {
                null
            }.also { if (it == null) refused++ }
        }
        if (received.isNotEmpty()) noteOperations(box, documentId, received.map { it.operation.id })
        if (received.isEmpty()) return Outcome(refused = refused)
        // Not reached through this access here yet (the folder's catalog not here), or not here (its snapshot): it waits
        if (host.sharing.stateOf(documentId, via) == null) return Outcome(waiting = true, refused = refused)
        val document = host.receiving(documentId) ?: return Outcome(waiting = true, refused = refused)
        try {
            // The ones applied already (replayed, or left by this device) are not checked again
            val fresh = document.open.edit { session -> received.filter { it.operation.id.sequence > session.lastApplied(it.operation.id.replica) } }
            if (fresh.isEmpty()) return Outcome(refused = refused)
            val sorted = host.intake.sort(documentId, fresh) ?: return Outcome(waiting = true, refused = refused)
            val taken = host.intake.takeEach(documentId, sorted, document.open, document.remember)
            val left = document.apply(taken.operations)
            val waits = sorted.waiting.isNotEmpty() || taken.ahead.isNotEmpty() || left.isNotEmpty()
            return Outcome(waiting = waits, refused = refused + taken.refused, taken = taken.operations.size - left.size)
        } finally {
            document.release()
        }
    }

    private suspend fun takeCatalog(box: Box, entry: CatalogEntry): Outcome {
        val access = box.access
        if (!access.space) return Outcome.REFUSED
        val spaceId = access.sharingId
        val library = host.spaces ?: return Outcome.NOTHING
        val seal = OperationSeal(box.key)
        var refused = 0
        val pending = entry.operations.mapNotNull { sealed ->
            try {
                val proof = seal.open(sealed)
                val operation = SyncCodec.decodeCatalogOperation(proof.content)
                if (operation.id.replica != sealed.replica || operation.id.sequence != sealed.sequence) null else operation to proof
            } catch (_: SyncException) {
                null
            }.also { if (it == null) refused++ }
        }.toMutableList()
        if (pending.isNotEmpty()) update(box) { cursor -> cursor.copy(catalog = merge(cursor.catalog, pending.map { it.first.id })) }
        val applied = pending.map { it.first.id.replica }.distinct().associateWith { library.lastApplied(spaceId, it) }
        pending.removeAll { (operation, _) -> operation.id.sequence <= (applied[operation.id.replica] ?: 0L) }
        if (pending.isEmpty()) return Outcome(refused = refused)
        val membership = host.spaceSharing?.spaces?.membershipOf(spaceId) ?: return Outcome(waiting = true, refused = refused)
        val (taken, notAdmitted) = host.intake.takeCatalogEach(spaceId, membership, pending)
        if (taken.isNotEmpty()) host.catalogTaken(spaceId, taken)
        return Outcome(waiting = pending.isNotEmpty(), refused = refused + notAdmitted, taken = taken.size)
    }

    private fun sharingOf(space: Boolean): DocumentSharing? = if (space) host.spaceSharing?.spaces else host.sharing

    private suspend fun takeMembership(box: Box, entry: MembershipEntry): Outcome {
        val access = box.access
        val sharing = sharingOf(access.space) ?: return Outcome.NOTHING
        val state = sharing.stateOf(access.sharingId, null) ?: return Outcome.NOTHING
        val membership = entry.membership.open(state.owner)
        if (membership == null) {
            // Not the owner's: the members write theirs again
            update(box) { it.copy(slots = it.slots - MEMBERSHIP_SLOT) }
            return Outcome.REFUSED
        }
        update(box) { it.copy(slots = it.slots + (MEMBERSHIP_SLOT to membership.version)) }
        if (sharing.adopt(access.sharingId, null, entry.membership) == null) return Outcome.NOTHING
        host.membershipAdopted(access.sharingId, access.space)
        return Outcome(taken = 1)
    }

    private suspend fun takeMlsCommit(box: Box, entry: MlsCommitEntry): Outcome {
        val access = box.access
        val sharing = sharingOf(access.space) ?: return Outcome.NOTHING
        return when (sharing.applyMlsCommit(access.sharingId, null, entry.fromEpoch, entry.commit, entry.membership)) {
            is CommitOutcome.Advanced, is CommitOutcome.Removed -> {
                host.membershipAdopted(access.sharingId, access.space)
                Outcome(taken = 1)
            }
            CommitOutcome.DuplicateOrStale -> {
                val currentEpoch = sharing.stateOf(access.sharingId, null)?.epoch ?: 0
                if (entry.fromEpoch > currentEpoch) Outcome.WAITS else Outcome.NOTHING
            }
            CommitOutcome.Rejected -> Outcome.REFUSED
        }
    }

    private suspend fun takeAccessMembership(box: Box, slot: String, entry: AccessMembershipEntry): Outcome {
        val access = box.access
        val documentId = entry.documentId
        val membership = entry.membership.open(entry.owner) ?: return Outcome.REFUSED
        if (slot != box.mailbox.slot(accessSlot(documentId, membership.documentId))) return Outcome.REFUSED
        val via = when {
            membership.kind == MembershipKind.DOCUMENT && membership.documentId == documentId -> null
            membership.kind == MembershipKind.SPACE -> membership.documentId
            else -> return Outcome.REFUSED
        }
        update(box) { it.copy(slots = it.slots + (accessSlot(documentId, membership.documentId) to membership.version)) }
        // A document of this access only
        if (!access.space && documentId != access.sharingId) return Outcome.REFUSED
        if (access.space && host.sharing.stateOf(documentId, access.sharingId) == null) return Outcome.WAITS
        val accesses = host.sharing.accessOf(documentId) ?: return Outcome.WAITS
        // An access of this device: its membership comes from its own mailbox
        if (accesses.of(via) != null) return Outcome.NOTHING
        if (!host.isAnchored(documentId, via, membership, entry.owner, entry.placement)) return Outcome.WAITS
        if (!host.sharing.learn(documentId, via, entry.owner, entry.membership, entry.placement)) return Outcome.NOTHING
        host.accessMembershipLearned(documentId, AccessMembership(entry.membership, entry.owner, entry.placement))
        return Outcome(taken = 1)
    }

    /**
     * What a member says it has of the documents of the access, signed by it: taken for that device
     * only (in the slot of that device, of this access), merged with what was known (the largest),
     * then the logs compacted from it, as from the `KnownVersions` of a connection.
     */
    private suspend fun takeVersions(box: Box, slot: String, entry: VersionsEntry): Outcome {
        val access = box.access
        val versions = entry.versions.open(access.sharingId) ?: return Outcome.REFUSED
        if (slot != box.mailbox.slot(versionsSlot(versions.device))) return Outcome.REFUSED
        if (versions.device == device || access.membership.memberOf(versions.device) == null) return Outcome.NOTHING
        update(box) { it.copy(slots = it.slots + (versionsSlot(versions.device) to maxOf(1L, it.slots[versionsSlot(versions.device)] ?: 0L))) }
        val via = if (access.space) access.sharingId else null
        val documentIds = documentsOf(access).toSet()
        var taken = 0
        for ((documentId, vector) in versions.versions) {
            if (documentId !in documentIds || host.sharing.stateOf(documentId, via) == null) continue
            host.sharing.recordVersions(documentId, via, mapOf(versions.device to vector))
            host.compact(documentId)
            taken++
        }
        return Outcome(taken = if (taken > 0) 1 else 0)
    }

    /**
     * A part of an entry larger than a record: kept for the visit until every part is here, then the
     * entry is put together and taken (its parts read again with it when it waits). A part not of
     * the protocol, or parts larger together than [MailboxCodec.MAX_ENTRY], are refused.
     */
    private suspend fun takePart(box: Box, position: Long, part: PartEntry): Outcome {
        if (part.count !in 2..MAX_PARTS || part.index !in 0 until part.count || part.bytes.size > PART_SIZE || part.entry.length > 64) return Outcome.REFUSED
        val held = parts.getOrPut(box.id to part.entry) { Parts(part.count) }
        if (held.count != part.count) return Outcome.REFUSED
        if (held.bytes[part.index] == null) {
            held.size += part.bytes.size
            if (held.size > MailboxCodec.MAX_ENTRY) return Outcome.REFUSED
            held.bytes[part.index] = part.bytes
        }
        held.positions += position
        if (held.bytes.any { it == null }) return Outcome.WAITS
        if (held.done) return Outcome.NOTHING
        held.done = true
        val whole = ByteArray(held.size.toInt())
        var at = 0
        for (bytes in held.bytes) {
            bytes!!.copyInto(whole, at)
            at += bytes.size
        }
        val entry = try {
            MailboxCodec.decodeEntry(whole)
        } catch (_: SyncException) {
            return Outcome.REFUSED
        }
        if (entry is PartEntry) return Outcome.REFUSED
        val outcome = take(box, position, null, entry)
        if (outcome.waiting) assembled += Waiting(box, held.positions.sorted(), null, entry)
        return Outcome(refused = outcome.refused, taken = outcome.taken)
    }

    /**
     * A document new to this device in a shared folder, signed by its giver: taken from a device
     * that may give it only (the owner of the folder, or the giver it confirmed, else the device
     * that brought it), as the snapshot of a connection; nothing when the document is here.
     */
    private suspend fun takeSnapshot(box: Box, entry: SnapshotEntry): Outcome {
        val access = box.access
        val signed = entry.snapshot
        if (!access.space || !signed.isSigned()) return Outcome.REFUSED
        val documentId = signed.documentId
        val library = host.spaces ?: return Outcome.NOTHING
        // In the folder here (its catalog may come later in the visit)
        if (library.view(access.sharingId).none { it.id == documentId && it.kind == CatalogItemKind.DOCUMENT }) return Outcome.WAITS
        if (host.sharing.stateOf(documentId, access.sharingId) == null) return Outcome.WAITS
        if (!host.intake.mayGive(documentId, signed.giver)) return Outcome.REFUSED
        val message = try {
            SyncCodec.decodeOrThrow(signed.snapshot)
        } catch (_: Exception) {
            return Outcome.REFUSED
        }
        if (message !is Snapshot || message.snapshot.id != documentId) return Outcome.REFUSED
        return if (host.adopt(message.snapshot, message.base)) Outcome(taken = 1) else Outcome.NOTHING
    }

    /** The mailbox of [box] has the operations [ids] of [documentId]. */
    private fun noteOperations(box: Box, documentId: String, ids: List<OperationId>) = update(box) { cursor ->
        cursor.copy(operations = cursor.operations + (documentId to merge(cursor.operations[documentId].orEmpty(), ids)))
    }

    private fun merge(known: Map<String, Long>, ids: List<OperationId>): Map<String, Long> {
        val merged = known.toMutableMap()
        for (id in ids) if (id.sequence > (merged[id.replica] ?: 0L)) merged[id.replica] = id.sequence
        return merged
    }

    // ==========================================================
    // Leaving
    // ==========================================================

    private class Left(val left: Int, val leftFor: Set<String>, val full: Boolean)

    /**
     * Leaves in the mailbox of [box] (the current epoch of [access]) what its members not connected
     * may lack: the membership, the memberships of the other accesses of its documents, the
     * operations of this device and the ones of the others this access does not have the author of,
     * the changes of its catalog made here. Nothing while every member is connected.
     */
    private suspend fun leave(session: MailboxSession, access: Access, box: Box): Left {
        val members = access.membership.members.map { it.device }.filter { it != device }.toSet()
        val offline = members - host.connectedDevices(access.sharingId, access.space)
        if (offline.isEmpty()) return Left(0, emptySet(), false)
        var left = 0
        val isOwner = access.state.owner == device
        val canWrite = access.membership.memberOf(device)?.role?.let { Permission.WRITE_OPERATIONS in it.permissions } == true
        val version = access.membership.version
        for (target in access.boxes) {
            if (!target.current && target.epoch !in access.state.commits && access.state.mailboxSecrets.isNotEmpty()) continue
            if (isOwner && access.state.mailboxSecrets.isNotEmpty() && !target.mailbox.baseCapability.contentEquals(target.mailbox.capability)) {
                val policyMark = POLICY_MARK
                if ((cursorOf(target).slots[policyMark] ?: 0L) < version) {
                    val writerHashes = access.membership.members
                        .filter { Permission.WRITE_OPERATIONS in it.role.permissions }
                        .map { Sha256.of(it.device.encodeToByteArray()) }
                    val memberHashes = access.membership.members.map { Sha256.of(it.device.encodeToByteArray()) }
                    val ownerHash = Sha256.of(device.encodeToByteArray())
                    val slotOwners = buildMap {
                        put(target.mailbox.slot(MEMBERSHIP_SLOT), ownerHash)
                        for (member in access.membership.members) {
                            put(target.mailbox.slot(versionsSlot(member.device)), Sha256.of(member.device.encodeToByteArray()))
                        }
                    }
                    val policy = MailboxPolicy.sign(
                        identity = host.identity,
                        capability = target.capability,
                        baseCapability = target.mailbox.baseCapability,
                        version = version,
                        writers = writerHashes,
                        memberHashes = memberHashes,
                        slotOwners = slotOwners
                    )
                    if (session.setPolicy(target.capability, policy)) {
                        update(target) { it.copy(slots = it.slots + (policyMark to version)) }
                    }
                }
            }
            if ((cursorOf(target).slots[MEMBERSHIP_SLOT] ?: 0L) < version) {
                val signed = access.state.membership
                if (signed != null) {
                    when (putSlot(session, target, MEMBERSHIP_SLOT, MembershipEntry(signed))) {
                        PutResult.Full -> return Left(left, offline, true)
                        is PutResult.Refused -> {
                            // Only the owner owns MEMBERSHIP_SLOT under policy; non-owners still proceed to Versions/Operations
                            if (isOwner) return Left(left, offline, false)
                            update(target) { it.copy(slots = it.slots + (MEMBERSHIP_SLOT to version)) }
                        }
                        is PutResult.Stored -> {
                            left++
                            update(target) { it.copy(slots = it.slots + (MEMBERSHIP_SLOT to version)) }
                        }
                    }
                }
            }
            if (!target.current && isOwner) {
                val saved = access.state.commits[target.epoch]
                val commitBytes = saved?.commit?.let(::decodeBase64Url)
                val mark = mlsCommitMark(target.epoch)
                if (saved != null && commitBytes != null && mark !in cursorOf(target).slots) {
                    val record = target.seal.seal(RecordPlace.Log, MailboxCodec.encode(MailboxRecord(listOf(MlsCommitEntry(target.epoch, commitBytes, saved.membership)))))
                    val records = listOf(record)
                    val auth = MailboxAuth.signPut(host.identity, target.capability, null, records)
                    when (session.put(target.capability, null, records, auth)) {
                        PutResult.Full -> return Left(left, offline, true)
                        is PutResult.Refused -> return Left(left, offline, false)
                        is PutResult.Stored -> {
                            left++
                            update(target) { it.copy(slots = it.slots + (mark to 1L)) }
                        }
                    }
                }
            }
        }
        val documentIds = documentsOf(access)
        // The memberships of the other accesses of its documents
        val via = if (access.space) access.sharingId else null
        if (canWrite) {
            for (documentId in documentIds) {
                val accesses = host.sharing.accessOf(documentId) ?: continue
                for (state in accesses.all + accesses.learned) {
                    if (!state.learned && state.space == via) continue
                    val signed = state.membership ?: continue
                    val membership = state.members ?: continue
                    val name = accessSlot(documentId, membership.documentId)
                    if ((cursorOf(box).slots[name] ?: 0L) >= membership.version) continue
                    val placement = state.placement?.takeIf { state.learned || it.ref.space == via }
                    when (putSlot(session, box, name, AccessMembershipEntry(documentId, signed, state.owner, placement))) {
                        PutResult.Full -> return Left(left, offline, true)
                        is PutResult.Refused -> return Left(left, offline, false)
                        is PutResult.Stored -> {
                            left++
                            update(box) { it.copy(slots = it.slots + (name to membership.version)) }
                        }
                    }
                }
            }
        }
        // What this device has, for the others to compact their logs (the vectors only grow: their sum says whether they changed)
        val vectors = host.documents.store.versionVectors(documentIds).filterValues { it.isNotEmpty() }
        val sum = vectors.values.sumOf { it.values.sum() }
        val name = versionsSlot(device)
        val previousSum = cursorOf(box).slots[name]
        if (previousSum == null || (vectors.isNotEmpty() && sum > previousSum)) {
            val signed = SignedVersions.sign(host.identity, Versions(access.sharingId, device, vectors))
            if (signed.bytes.size < RECORD_BUDGET) {
                when (putSlot(session, box, name, VersionsEntry(signed))) {
                    PutResult.Full -> return Left(left, offline, true)
                    is PutResult.Refused -> return Left(left, offline, false)
                    is PutResult.Stored -> {
                        left++
                        update(box) { it.copy(slots = it.slots + (name to sum)) }
                    }
                }
            }
        }
        if (!canWrite) return Left(left, offline, false)
        // The log: the changes of the catalog made here, then the operations
        val entries = mutableListOf<Pair<MailboxEntry, () -> Unit>>()
        if (access.space) catalogToLeave(access, box)?.let { entries += it }
        for (documentId in documentIds) {
            if (access.space) snapshotToLeave(access, box, documentId, offline)?.let { entries += it }
            entries += operationsToLeave(access, box, documentId, offline)
        }
        if (entries.isEmpty()) return Left(left, offline, false)
        for (batch in pack(entries)) {
            val records = batch.map { record -> box.seal.seal(RecordPlace.Log, MailboxCodec.encode(MailboxRecord(record.map { it.first }))) }
            val auth = MailboxAuth.signPut(host.identity, box.capability, null, records)
            when (session.put(box.capability, null, records, auth)) {
                PutResult.Full -> return Left(left, offline, true)
                is PutResult.Refused -> return Left(left, offline, false)
                is PutResult.Stored -> {
                    left += records.size
                    batch.flatten().forEach { it.second() }
                }
            }
        }
        return Left(left, offline, false)
    }

    private suspend fun putSlot(session: MailboxSession, box: Box, name: String, entry: MailboxEntry): PutResult {
        val id = box.mailbox.slot(name)
        val record = box.seal.seal(RecordPlace.Slot(id), MailboxCodec.encode(MailboxRecord(listOf(entry))))
        val records = listOf(record)
        val auth = MailboxAuth.signPut(host.identity, box.capability, id, records)
        return session.put(box.capability, id, records, auth)
    }

    /** The documents of [access] this device has: the one shared on its own, or the documents of the shared folder. */
    private suspend fun documentsOf(access: Access): List<String> {
        if (!access.space) return listOf(access.sharingId)
        val library = host.spaces ?: return emptyList()
        return library.view(access.sharingId).filter { it.kind == CatalogItemKind.DOCUMENT }.map { it.id }
    }

    /** The changes of the catalog of the shared folder of [access] made here that its mailbox does not have, with what to note once left. */
    private suspend fun catalogToLeave(access: Access, box: Box): Pair<MailboxEntry, () -> Unit>? {
        val library = host.spaces ?: return null
        val spaceId = access.sharingId
        val mine = host.replica()
        val former = host.formerReplicas().filterTo(HashSet()) { access.membership.deviceOf(it) == device }
        val own = former + mine
        val has = cursorOf(box).catalog
        val known = library.versionVector(spaceId) + own.associateWith { has[it] ?: 0L }
        val operations = library.operationsAfter(spaceId, known).filter { it.id.replica in own }
        if (operations.isEmpty()) return null
        val seal = OperationSeal(box.key)
        val sealed = operations.map { operation ->
            val id = operation.id
            seal.seal(id.replica, id.sequence, OperationProof.signCatalog(host.identity, spaceId, id.replica, id.sequence, SyncCodec.encodeCatalogOperation(operation)))
        }
        val ids = operations.map { it.id }
        return CatalogEntry(sealed) to { update(box) { cursor -> cursor.copy(catalog = merge(cursor.catalog, ids)) } }
    }

    /**
     * The document [documentId] of the shared folder of [access], for the members [offline] that
     * may not have it (none of them said what it has of it): left once by a device that may give it,
     * signed, its operations after it.
     */
    private suspend fun snapshotToLeave(access: Access, box: Box, documentId: String, offline: Set<String>): Pair<MailboxEntry, () -> Unit>? {
        val name = snapshotMark(documentId)
        if (name in cursorOf(box).slots) return null
        val state = host.sharing.stateOf(documentId, access.sharingId) ?: return null
        if (offline.all { !state.versions[it].isNullOrEmpty() }) return null
        if (!host.intake.mayGive(documentId, device)) return null
        val open = host.documents.open(documentId) ?: return null
        val bytes = try {
            SyncCodec.encode(Snapshot(open.edit { it.document.snapshot() }, open.compactedOperations()))
        } finally {
            host.documents.close(open)
        }
        val entry = SnapshotEntry(SignedSnapshot.sign(host.identity, documentId, bytes))
        return entry to { update(box) { it.copy(slots = it.slots + (name to 1L)) } }
    }

    /** What the cursor of a mailbox says of the snapshot of [documentId] left there (it is no slot of the store). */
    private fun snapshotMark(documentId: String): String = "snapshot|$documentId"

    /** Cursor marker tracking whether an [MlsCommitEntry] for [epoch] has already been posted. */
    private fun mlsCommitMark(epoch: Int): String = "mls-commit|$epoch"

    /**
     * The operations of [documentId] to leave in the mailbox of [box] for the members [offline]:
     * this device's, and the others' whose author is not a member of the access; after what the
     * mailbox has as far as this device knows and what each of them said it has. In entries of a
     * part of a record each, with what to note once left.
     */
    private suspend fun operationsToLeave(access: Access, box: Box, documentId: String, offline: Set<String>): List<Pair<MailboxEntry, () -> Unit>> {
        val via = if (access.space) access.sharingId else null
        val state = host.sharing.stateOf(documentId, via) ?: return emptyList()
        val union = host.sharing.unionOf(documentId)
        val vector = host.documents.store.versionVectors(listOf(documentId))[documentId].orEmpty()
        if (vector.isEmpty()) return emptyList()
        val mine = host.replica()
        val former = host.formerReplicas()
        val ownFormer = former.filterTo(HashSet()) { union?.deviceOf(it) == device }
        val own = ownFormer + mine
        val unnamedFormer = former - ownFormer
        val has = cursorOf(box).operations[documentId].orEmpty()
        val known = vector.mapValues { (replica, last) ->
            // Former replicas named nowhere are left out (the snapshot holds them)
            if (replica in unnamedFormer) return@mapValues last
            // The author in the access leaves its own; the others' are relayed
            if (replica !in own && (!relays || access.membership.knows(replica))) return@mapValues last
            val said = offline.minOf { state.versions[it]?.get(replica) ?: 0L }
            maxOf(has[replica] ?: 0L, said)
        }
        if (vector.all { (replica, last) -> last <= (known[replica] ?: 0L) }) return emptyList()
        val open = host.documents.open(documentId) ?: return emptyList()
        val operations: List<Operation>
        val proofs: Map<OperationId, OperationProof>
        try {
            operations = open.operationsAfter(known)
            proofs = open.proofs(operations.filter { it.id.replica !in own }.map { it.id }).mapNotNull { (id, bytes) -> OperationProof.decode(bytes)?.let { id to it } }.toMap()
        } finally {
            host.documents.close(open)
        }
        val seal = OperationSeal(if (access.space) box.key.forDocument(documentId) else box.key)
        val sealed = operations.mapNotNull { operation ->
            val id = operation.id
            val proof = if (id.replica in own) {
                OperationProof.sign(host.identity, documentId, id.replica, id.sequence, SyncCodec.encodeOperation(operation))
            } else {
                proofs[id]
            } ?: return@mapNotNull null
            seal.seal(id.replica, id.sequence, proof)
        }
        val entries = mutableListOf<Pair<MailboxEntry, () -> Unit>>()
        var chunk = mutableListOf<SealedOperation>()
        var size = 0
        fun flush() {
            if (chunk.isEmpty()) return
            val done = chunk.map { OperationId(it.replica, it.sequence) }
            entries += OperationsEntry(documentId, chunk) to { noteOperations(box, documentId, done) }
            chunk = mutableListOf()
            size = 0
        }
        for (operation in sealed) {
            if (size + sizeOf(operation) > ENTRY_BUDGET) flush()
            chunk += operation
            size += sizeOf(operation)
            // Larger than an entry: alone, in parts
            if (size > ENTRY_BUDGET) flush()
        }
        flush()
        return entries
    }

    private fun sizeOf(operation: SealedOperation): Int = operation.content.size + operation.signature.size + operation.replica.length + 32

    private fun sizeOf(entry: MailboxEntry): Int = when (entry) {
        is OperationsEntry -> entry.operations.sumOf { sizeOf(it) } + entry.documentId.length + 32
        is CatalogEntry -> entry.operations.sumOf { sizeOf(it) } + 32
        else -> MailboxCodec.encodeEntry(entry).size
    }

    /** The entries in records of [RecordSeal.MAX_PAYLOAD] at most, the records in puts of [MAX_PUT_BYTES] at most. */
    internal fun pack(entries: List<Pair<MailboxEntry, () -> Unit>>): List<List<List<Pair<MailboxEntry, () -> Unit>>>> {
        val records = mutableListOf<List<Pair<MailboxEntry, () -> Unit>>>()
        var record = mutableListOf<Pair<MailboxEntry, () -> Unit>>()
        var size = 0
        for (entry in entries) {
            var entrySize = sizeOf(entry.first)
            if (entrySize > RECORD_BUDGET) {
                val bytes = MailboxCodec.encodeEntry(entry.first)
                if (bytes.size > MailboxCodec.MAX_ENTRY) continue
                if (bytes.size > RECORD_BUDGET) {
                    // Split into multiple PartEntry records (guaranteed >= 2 parts since PART_SIZE < RECORD_BUDGET)
                    val id = randomReader()
                    val chunks = (bytes.indices step PART_SIZE).map { bytes.copyOfRange(it, minOf(it + PART_SIZE, bytes.size)) }
                    chunks.forEachIndexed { index, chunk ->
                        records += listOf(PartEntry(id, index, chunks.size, chunk) to (if (index == chunks.lastIndex) entry.second else ({})))
                    }
                    continue
                }
                // Estimated size exceeded RECORD_BUDGET, but encoded CBOR fits in a single record
                entrySize = bytes.size
            }
            if (record.isNotEmpty() && size + entrySize > RECORD_BUDGET) {
                records += record
                record = mutableListOf()
                size = 0
            }
            record += entry
            size += entrySize
        }
        if (record.isNotEmpty()) records += record
        return records.chunked(MAX_PUT_BYTES / RecordSeal.MAX_RECORD)
    }

    private fun randomReader(): String = CryptographyRandom.nextBytes(READER_SIZE).joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }

    companion object {
        private const val POLICY_MARK: String = "mailbox-policy"

        /** What a fetch asks for at most: 4 MiB. */
        const val MAX_FETCH_BYTES: Int = 4 * 1024 * 1024

        /** The fetches of one mailbox in a visit, at most (a store saying it has always more stops there). */
        const val MAX_FETCHES: Int = 64

        /** The records read again at the next visit, by mailbox, at most (>= MAX_PARTS so multi-part entries reassemble). */
        const val MAX_REREADS: Int = 128

        /** The entries waiting in a visit, at most. */
        const val MAX_WAITING: Int = 20_000

        /** The rounds of trying again what waits, at the end of a visit. */
        const val MAX_ROUNDS: Int = 16

        /** What a put carries at most: 4 MiB. */
        const val MAX_PUT_BYTES: Int = 4 * 1024 * 1024

        /** The entries of a record, before their encoding, at most (the record holds some more). */
        const val RECORD_BUDGET: Int = RecordSeal.MAX_PAYLOAD - 64 * 1024

        /** An entry of operations at most: larger ones are left in parts (phase 5) or to the connections. */
        const val ENTRY_BUDGET: Int = 256 * 1024

        const val READER_SIZE = 16

        /** The bytes of a part of an entry larger than a record. */
        const val PART_SIZE: Int = RECORD_BUDGET - 4 * 1024

        /** The parts of an entry at most. */
        const val MAX_PARTS: Int = MailboxCodec.MAX_ENTRY / PART_SIZE + 1
    }
}
