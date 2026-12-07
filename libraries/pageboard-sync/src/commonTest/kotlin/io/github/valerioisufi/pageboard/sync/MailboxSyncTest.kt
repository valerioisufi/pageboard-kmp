package io.github.valerioisufi.pageboard.sync

import io.github.valerioisufi.pageboard.model.Stamp
import io.github.valerioisufi.pageboard.model.change.DocumentSnapshot
import io.github.valerioisufi.pageboard.model.change.Operation
import io.github.valerioisufi.pageboard.model.change.OperationId
import io.github.valerioisufi.pageboard.model.change.RenameDocument
import io.github.valerioisufi.pageboard.model.change.snapshot
import io.github.valerioisufi.pageboard.platform.currentTimeMillis
import io.github.valerioisufi.pageboard.store.InMemoryKeyValueStorage
import io.github.valerioisufi.pageboard.store.KeyValueDocumentStore
import io.github.valerioisufi.pageboard.store.OpenDocuments
import io.github.valerioisufi.pageboard.store.space.SpaceLibrary
import io.github.valerioisufi.pageboard.sync.protocol.DeviceIdentity
import io.github.valerioisufi.pageboard.sync.protocol.DocumentKey
import io.github.valerioisufi.pageboard.sync.protocol.InMemoryMlsGroupService
import io.github.valerioisufi.pageboard.sync.protocol.InMemoryNetwork
import io.github.valerioisufi.pageboard.sync.protocol.Invitation
import io.github.valerioisufi.pageboard.sync.protocol.OperationProof
import io.github.valerioisufi.pageboard.sync.protocol.OperationSeal
import io.github.valerioisufi.pageboard.sync.protocol.RecordPlace
import io.github.valerioisufi.pageboard.sync.protocol.RecordSeal
import io.github.valerioisufi.pageboard.sync.protocol.Replica
import io.github.valerioisufi.pageboard.sync.protocol.Role
import io.github.valerioisufi.pageboard.sync.protocol.SealedOperation
import io.github.valerioisufi.pageboard.sync.protocol.mailbox
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/**
 * The changes left for the devices offline in a store (see `docs/plans/store-and-forward-relay.md`,
 * phase 3): devices through their engines, never online together, the store in memory, honest or
 * not.
 */
class MailboxSyncTest {

    /** A device keeping spaces, its engine made again by [restart] (its store and its cursors kept). */
    private class Device(val name: String, private val scope: CoroutineScope, test: TestScope, network: InMemoryNetwork) {
        val identity = DeviceIdentity.generate()
        val store = KeyValueDocumentStore(
            InMemoryKeyValueStorage().apply {
                set("pageboard.index", """{"replicaId":"${Replica.of(identity.publicKey)}","identitySlot":"${DeviceIdentity.DEFAULT_SLOT}"}""")
            },
            scope = scope
        )
        val documents = OpenDocuments(store, StandardTestDispatcher(test.testScheduler), scope)
        val shared = StoreSharedDocuments(store, documents)
        val cursors = PreferenceMailboxCursors(store)
        val library: SpaceLibrary = SpaceLibrary(store, store, scope, keptApart = { spaceId, documentId, _ -> engine.keepsApart(spaceId, documentId) })
        val mls = InMemoryMlsGroupService(identity)
        var engine: SyncEngine = newEngine()
        val transport = network.transport(name)
        private val connections = mutableListOf<Job>()

        private fun newEngine() = SyncEngine(documents, shared, scope, { name }, identity = identity, keepAliveMs = 0, spaces = library, mailboxCursors = cursors, mls = mls)

        init {
            scope.launch { transport.incoming.collect { engine.accept(it) } }
        }

        /** The application started again: a new engine on what was kept. */
        suspend fun restart() {
            engine.stop()
            engine = newEngine()
        }

        suspend fun join(invitation: Invitation, root: SpaceRoot? = null) {
            if (root != null) engine.joinSpace(invitation, root) else engine.join(invitation)
            connections += engine.connect(transport.connect(invitation.addresses.getValue(MEMORY)), invitation.documentId, invitation.key)
        }

        suspend fun connectTo(address: String) {
            val connected = engine.peers.value.mapTo(HashSet()) { it.documentId }
            for ((id, key) in engine.connectionKeys().distinctBy { it.first }) {
                if (id !in connected) connections += engine.connect(transport.connect(address), id, key)
            }
        }

        suspend fun snapshot(documentId: String): DocumentSnapshot {
            val open = assertNotNull(documents.open(documentId))
            return open.edit { it.document.snapshot() }.also { documents.close(open) }
        }

        suspend fun title(documentId: String): String = snapshot(documentId).title

        suspend fun rename(documentId: String, title: String) {
            val open = assertNotNull(documents.open(documentId))
            open.edit { it.submit(RenameDocument(title)) }
            documents.close(open)
        }

        /** The operations of this device's log of [documentId]. */
        suspend fun operations(documentId: String): List<Operation> {
            val open = assertNotNull(documents.open(documentId))
            return open.operationsAfter(emptyMap()).also { documents.close(open) }
        }

        suspend fun replica(): String = documents.replicaId()

        suspend fun folderOf(id: String): String? =
            store.folders.first().firstOrNull { it.id == id }?.parentId ?: store.documents.first().firstOrNull { it.id == id }?.folderId

        suspend fun offline() {
            engine.stop()
            connections.clear()
        }

        val device: String get() = identity.publicKey
    }

    private suspend fun TestScope.exchange(a: Device, b: Device) {
        repeat(40) {
            advanceUntilIdle()
            val missing = listOf(a, b).any { device ->
                val connected = device.engine.peers.value.mapTo(HashSet()) { it.documentId }
                device.engine.connectionKeys().any { it.first !in connected }
            }
            if (it > 1 && !missing) return
            a.connectTo(b.name)
            b.connectTo(a.name)
        }
        advanceUntilIdle()
    }

    private suspend fun TestScope.visit(device: Device, store: MailboxStore): MailboxVisit {
        advanceUntilIdle()
        return device.engine.visit(store).also { advanceUntilIdle() }
    }

    private fun syncTest(block: suspend TestScope.(CoroutineScope) -> Unit) = runTest(timeout = 5.minutes) {
        val failures = mutableListOf<Throwable>()
        val work = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler) + CoroutineExceptionHandler { _, e -> failures += e })
        try {
            block(work)
        } finally {
            work.cancel()
        }
        assertEquals(emptyList(), failures.map { it.toString() }, "failures not caught by the engines")
    }

    /** Ada's notes shared with [others] (editors unless said), every device connected once, then all offline. */
    private suspend fun TestScope.shareNotes(work: CoroutineScope, network: InMemoryNetwork, vararg others: Pair<String, Role>): Pair<String, List<Device>> {
        val ada = Device("ada", work, this, network)
        ada.library.start()
        val notes = ada.store.createDocument("Notes")
        val devices = listOf(ada) + others.map { (name, role) ->
            val device = Device(name, work, this, network)
            device.library.start()
            val invitation = assertNotNull(ada.engine.invite(notes.id, "Notes", role, addresses = mapOf(MEMORY to "ada")))
            device.join(invitation)
            advanceUntilIdle()
            exchange(ada, device)
            assertEquals(ada.snapshot(notes.id), device.snapshot(notes.id))
            device
        }
        devices.forEach { it.offline() }
        advanceUntilIdle()
        return notes.id to devices
    }

    @Test
    fun aChangeReachesADeviceThatWasNeverOnlineWithItsAuthor() = syncTest { work ->
        val (notes, devices) = shareNotes(work, InMemoryNetwork(), "bob" to Role.EDITOR)
        val (ada, bob) = devices
        val store = InMemoryMailboxStore()

        ada.rename(notes, "Waves")
        assertTrue(visit(ada, store).left > 0, "left for Bob")
        visit(bob, store)
        assertEquals("Waves", bob.title(notes))

        // And back, Ada offline meanwhile
        bob.rename(notes, "Optics")
        visit(bob, store)
        visit(ada, store)
        assertEquals("Optics", ada.title(notes))
        assertEquals(ada.snapshot(notes), bob.snapshot(notes))
        assertEquals(setOf(bob.device), assertNotNull(ada.engine.mailboxOf(notes)).leftFor)
        // A visit with nothing new leaves nothing
        assertEquals(0, visit(ada, store).left)
    }

    @Test
    fun theChangesOfASharedFolderReachADeviceOffline() = syncTest { work ->
        val network = InMemoryNetwork()
        val ada = Device("ada", work, this, network)
        val bob = Device("bob", work, this, network)
        ada.library.start()
        bob.library.start()
        assertTrue(ada.store.createFolder("Course", null))
        val course = ada.store.folders.first().single().id
        val notes = ada.store.createDocument("Notes", folderId = course)
        val old = ada.store.createDocument("Old", folderId = course)
        val spaceId = assertNotNull(ada.engine.shareSpace(course))
        val invitation = assertNotNull(ada.engine.invite(spaceId, "Course", Role.EDITOR, addresses = mapOf(MEMORY to "ada")))
        bob.join(invitation, SpaceRoot.NewFolder)
        advanceUntilIdle()
        exchange(ada, bob)
        assertEquals(ada.snapshot(notes.id), bob.snapshot(notes.id))
        ada.offline()
        bob.offline()
        advanceUntilIdle()
        val store = InMemoryMailboxStore()

        // A folder made, the notes moved into it and renamed, the old ones in the trash
        assertTrue(ada.store.createFolder("Week 2", course))
        val week = ada.store.folders.first().single { it.name == "Week 2" }.id
        assertTrue(ada.store.moveDocument(notes.id, week))
        ada.rename(notes.id, "Waves")
        assertTrue(ada.store.trashDocument(old.id))
        advanceUntilIdle()
        visit(ada, store)
        visit(bob, store)
        assertNotNull(bob.store.folders.first().firstOrNull { it.id == week }, "the folder made")
        assertEquals(week, bob.folderOf(notes.id))
        assertEquals("Waves", bob.title(notes.id))
        assertTrue(bob.store.trash.first().any { it.id == old.id })
        // One mailbox for the folder and its documents
        assertEquals(1, store.mailboxIds().size)
    }

    /** Ada's course with her notes in it, shared on their own too: Bob in the folder only, Carl in the notes only. */
    private suspend fun TestScope.acrossAccesses(work: CoroutineScope): List<Device> {
        val network = InMemoryNetwork()
        val ada = Device("ada", work, this, network)
        val bob = Device("bob", work, this, network)
        val carl = Device("carl", work, this, network)
        listOf(ada, bob, carl).forEach { it.library.start() }
        assertTrue(ada.store.createFolder("Course", null))
        val course = ada.store.folders.first().single().id
        val notes = ada.store.createDocument("Notes", folderId = course)
        val spaceId = assertNotNull(ada.engine.shareSpace(course))
        val ofFolder = assertNotNull(ada.engine.invite(spaceId, "Course", Role.EDITOR, addresses = mapOf(MEMORY to "ada")))
        val ofNotes = assertNotNull(ada.engine.invite(notes.id, "Notes", Role.EDITOR, addresses = mapOf(MEMORY to "ada")))
        advanceUntilIdle()
        bob.join(ofFolder, SpaceRoot.NewFolder)
        advanceUntilIdle()
        exchange(ada, bob)
        carl.join(ofNotes)
        advanceUntilIdle()
        exchange(ada, carl)
        assertEquals(ada.snapshot(notes.id), bob.snapshot(notes.id))
        assertEquals(ada.snapshot(notes.id), carl.snapshot(notes.id))
        listOf(ada, bob, carl).forEach { it.offline() }
        advanceUntilIdle()
        return listOf(ada, bob, carl)
    }

    @Test
    fun aDeviceInTwoAccessesRelaysTheChangesBetweenThem() = syncTest { work ->
        val (ada, bob, carl) = acrossAccesses(work)
        val notes = ada.store.documents.first().single().id
        val store = InMemoryMailboxStore()

        // Carl's change: to Bob through the mailboxes only, relayed by Ada from the notes' to the folder's
        carl.rename(notes, "Carl's")
        visit(carl, store)
        visit(ada, store)
        assertEquals("Carl's", ada.title(notes))
        visit(bob, store)
        assertEquals("Carl's", bob.title(notes), "Bob knows Carl from the membership of the notes left in the folder's mailbox")

        // Bob's change: to Carl
        bob.rename(notes, "Bob's")
        visit(bob, store)
        visit(ada, store)
        visit(carl, store)
        assertEquals("Bob's", carl.title(notes))
        assertEquals(bob.snapshot(notes), carl.snapshot(notes))
    }

    @Test
    fun withoutTheRelayBetweenAccessesTheChangeNeverReachesTheOther() = syncTest { work ->
        val (ada, bob, carl) = acrossAccesses(work)
        val notes = ada.store.documents.first().single().id
        val store = InMemoryMailboxStore()
        ada.engine.mailboxRelays = false
        carl.rename(notes, "Carl's")
        visit(carl, store)
        visit(ada, store)
        assertEquals("Carl's", ada.title(notes))
        visit(bob, store)
        visit(ada, store)
        visit(bob, store)
        assertEquals("Notes", bob.title(notes), "nothing else carries it")
    }

    @Test
    fun aMemberOfflineDuringARemovalLearnsOfTheNewKeyAndItsChangesAreStillTaken() = syncTest { work ->
        val (notes, devices) = shareNotes(work, InMemoryNetwork(), "bob" to Role.EDITOR, "carl" to Role.EDITOR)
        val (ada, bob, carl) = devices
        val store = InMemoryMailboxStore()

        // Carl, about to be removed, leaves a change after the removal (it reaches the store first)
        val epochBeforeRemoval = assertNotNull(ada.shared.stateOf(notes)).epoch
        ada.engine.removeMember(notes, carl.device)
        advanceUntilIdle()
        carl.rename(notes, "Carl's, after his removal")
        visit(carl, store)
        val expectedEpoch = epochBeforeRemoval + 1
        assertEquals(expectedEpoch, assertNotNull(ada.shared.stateOf(notes)).epoch)

        // Ada leaves the MLS commit & new membership in the old mailbox too; Bob advances via the old mailbox
        visit(ada, store)
        assertEquals("Notes", ada.title(notes), "Carl's change after his removal is not taken")
        visit(bob, store)
        assertEquals("Notes", bob.title(notes), "nor by Bob, who learned the removal")
        assertNull(bob.engine.memberships.value.getValue(notes).memberOf(carl.device))
        assertEquals(expectedEpoch, assertNotNull(bob.shared.stateOf(notes)).epoch, "Bob advances offline via MlsCommitEntry")

        // Bob's changes meanwhile go to the new epoch mailbox: Ada reads them directly
        bob.rename(notes, "Bob's")
        visit(bob, store)
        visit(ada, store)
        assertEquals("Bob's", ada.title(notes))

        // Carl learned of his removal from the old mailbox, and reads nothing more
        visit(carl, store)
        assertNull(carl.engine.memberships.value[notes]?.memberOf(carl.device))
        assertEquals(0, visit(carl, store).mailboxes)

        // Bob meets Ada: already on the new epoch, nothing is missing
        exchange(ada, bob)
        assertFalse(assertNotNull(bob.engine.mailboxOf(notes)).newKeyMissing)
    }

    @Test
    fun aStoreNotToBeTrustedNeverMakesADeviceTakeWhatAConnectionRefuses() = syncTest { work ->
        for (dishonesty in InMemoryMailboxStore.Dishonesty.entries) {
            val network = InMemoryNetwork()
            val (notes, devices) = shareNotes(work, network, "bob" to Role.EDITOR)
            val (ada, bob) = devices
            val store = InMemoryMailboxStore().also { it.dishonesty = setOf(dishonesty) }
            // Changes in several records, both ways
            for (i in 1..4) {
                ada.rename(notes, "Ada $i")
                visit(ada, store)
                bob.rename(notes, "Bob $i")
                visit(bob, store)
            }
            visit(ada, store)
            visit(bob, store)
            store.release()
            visit(ada, store)
            visit(bob, store)
            assertTrue(ada.engine.refusedOf(notes).none { it.reason != RefusedChanges.Reason.NOT_ALLOWED }, "$dishonesty: nothing refused but what was invented")
            // Once they meet: the same
            exchange(ada, bob)
            assertEquals(ada.snapshot(notes), bob.snapshot(notes), "$dishonesty")
            if (dishonesty == InMemoryMailboxStore.Dishonesty.INVENTING) assertTrue(assertNotNull(ada.engine.mailboxOf(notes)).refused > 0)
            ada.offline()
            bob.offline()
            advanceUntilIdle()
        }
    }

    @Test
    fun whatDoesNotCheckIsLeftOutAndTheRestOfTheRecordTaken() = syncTest { work ->
        val (notes, devices) = shareNotes(work, InMemoryNetwork(), "bob" to Role.EDITOR, "carl" to Role.READER)
        val (ada, bob, carl) = devices
        val store = InMemoryMailboxStore()
        val key = assertNotNull(bob.shared.stateOf(notes)?.key)
        val mailbox = assertNotNull(bob.engine.mailboxKeyOf(notes))
        val seal = OperationSeal(key)

        // Bob's change, as his engine signs it
        bob.rename(notes, "Bob's")
        val own = bob.operations(notes).last()
        fun signed(identity: DeviceIdentity, operation: Operation) =
            seal.seal(operation.id.replica, operation.id.sequence, OperationProof.sign(identity, notes, operation.id.replica, operation.id.sequence, SyncCodec.encodeOperation(operation)))
        val good = signed(bob.identity, own)
        // Bob passing his change for one of Ada's; Carl, a reader, changing it; Bob's next change stamped hours ahead
        val adaReplica = ada.replica()
        val forged = signed(bob.identity, Operation(OperationId(adaReplica, 99), own.stamp.copy(replica = adaReplica), own.change))
        val carlReplica = carl.replica()
        val reader = signed(carl.identity, Operation(OperationId(carlReplica, 1), own.stamp.copy(replica = carlReplica), own.change))
        val ahead = signed(bob.identity, Operation(OperationId(own.id.replica, own.id.sequence + 1), Stamp(currentTimeMillis() + 3 * 60 * 60 * 1000L, 0, own.id.replica), RenameDocument("Ahead")))
        val records = RecordSeal(mailbox)
        fun record(vararg entries: MailboxEntry) = records.seal(RecordPlace.Log, MailboxCodec.encode(MailboxRecord(entries.toList())))
        val session = store.open()
        session.put(
            mailbox.capability, null,
            listOf(
                record(OperationsEntry(notes, listOf(forged, reader, good, ahead))),
                // Of another mailbox; random bytes; nested too deep
                RecordSeal(DocumentKey.generate().mailbox()).seal(RecordPlace.Log, MailboxCodec.encode(MailboxRecord(listOf(OperationsEntry(notes, listOf(good)))))),
                Random(5).nextBytes(2000),
                records.seal(RecordPlace.Log, ByteArray(1000) { 0x81.toByte() }),
                // An entry of another document; operations in a slot
                record(OperationsEntry("another", listOf(good)))
            )
        )
        val slot = mailbox.slot(MEMBERSHIP_SLOT)
        session.put(mailbox.capability, slot, listOf(records.seal(RecordPlace.Slot(slot), MailboxCodec.encode(MailboxRecord(listOf(OperationsEntry(notes, listOf(good))))))))
        session.close()

        val visit = visit(ada, store)
        assertEquals("Bob's", ada.title(notes), "the rest of the record taken")
        assertTrue(visit.refused >= 6, "counted: $visit")
        assertEquals(setOf(RefusedChanges.Reason.NOT_ALLOWED, RefusedChanges.Reason.CLOCK_AHEAD), ada.engine.refusedOf(notes).map { it.reason }.toSet())
        assertEquals(1, visit.waiting, "the change stamped ahead waits for the clock here")
        // The engine goes on: a connection later, the same
        exchange(ada, bob)
        assertEquals(ada.snapshot(notes), bob.snapshot(notes))
    }

    @Test
    fun theChangeOfADeviceAdmittedMeanwhileIsTakenOnceItsMembershipComes() = syncTest { work ->
        val network = InMemoryNetwork()
        val (notes, devices) = shareNotes(work, network, "bob" to Role.EDITOR)
        val (ada, bob) = devices
        val store = InMemoryMailboxStore()

        // Dan admitted while Bob is offline, then changing the notes
        val dan = Device("dan", work, this, network)
        dan.library.start()
        dan.join(assertNotNull(ada.engine.invite(notes, "Notes", Role.EDITOR, addresses = mapOf(MEMORY to "ada"))))
        advanceUntilIdle()
        exchange(ada, dan)
        ada.offline()
        dan.offline()
        advanceUntilIdle()
        dan.rename(notes, "Dan's")
        visit(dan, store)
        // Dan left the membership naming him too: a holder of the key writes an older one over it
        val key = assertNotNull(bob.engine.mailboxKeyOf(notes))
        val older = assertNotNull(bob.shared.stateOf(notes)?.membership)
        val slot = key.slot(MEMBERSHIP_SLOT)
        val session = store.open()
        session.put(key.capability, slot, listOf(RecordSeal(key).seal(RecordPlace.Slot(slot), MailboxCodec.encode(MailboxRecord(listOf(MembershipEntry(older)))))))
        session.close()

        // Bob does not know Dan yet: it waits, and is read again after a restart
        visit(bob, store)
        assertEquals("Notes", bob.title(notes))
        bob.restart()
        assertEquals("Notes", bob.title(notes))
        visit(ada, store)
        visit(bob, store)
        assertEquals("Dan's", bob.title(notes), "taken once the membership came")

        // In one visit: the membership and the change of a device admitted meanwhile
        val eve = Device("eve", work, this, network)
        eve.library.start()
        ada.engine.stop()
        eve.join(assertNotNull(ada.engine.invite(notes, "Notes", Role.EDITOR, addresses = mapOf(MEMORY to "ada"))))
        advanceUntilIdle()
        exchange(ada, eve)
        ada.offline()
        eve.offline()
        advanceUntilIdle()
        eve.rename(notes, "Eve's")
        visit(eve, store)
        visit(ada, store)
        visit(bob, store)
        assertEquals("Eve's", bob.title(notes))
    }

    @Test
    fun aDeviceBehindTheRetentionSaysSo() = syncTest { work ->
        val (notes, devices) = shareNotes(work, InMemoryNetwork(), "bob" to Role.EDITOR)
        val (ada, bob) = devices
        val store = InMemoryMailboxStore()
        ada.rename(notes, "Waves")
        visit(ada, store)
        visit(bob, store)
        assertFalse(assertNotNull(bob.engine.mailboxOf(notes)).missed)
        ada.rename(notes, "Optics")
        visit(ada, store)
        store.dropLogs()
        visit(bob, store)
        assertTrue(assertNotNull(bob.engine.mailboxOf(notes)).missed, "records dropped before Bob read them")
        assertEquals("Waves", bob.title(notes))
        exchange(ada, bob)
        assertEquals("Optics", bob.title(notes), "the connections bring the rest")
    }

    @Test
    fun aMailboxFullKeepsTheChangesForALaterVisit() = syncTest { work ->
        val (notes, devices) = shareNotes(work, InMemoryNetwork(), "bob" to Role.EDITOR)
        val (ada, bob) = devices
        val store = InMemoryMailboxStore()
        // Bob a reader of the mailbox, so that nothing is dropped before he takes it
        visit(bob, store)
        visit(bob, store)
        ada.rename(notes, "Waves")
        visit(ada, store)
        // The mailbox holds what it may now
        store.maxRecords = store.recordCount()
        ada.rename(notes, "Optics")
        visit(ada, store)
        assertTrue(assertNotNull(ada.engine.mailboxOf(notes)).full)
        visit(bob, store)
        assertEquals("Waves", bob.title(notes))
        // Room again: left at the next visit
        store.maxRecords = 20_000
        visit(ada, store)
        assertFalse(assertNotNull(ada.engine.mailboxOf(notes)).full)
        visit(bob, store)
        assertEquals("Optics", bob.title(notes))
    }

    @Test
    fun nothingIsLeftWhileEveryMemberIsConnected() = syncTest { work ->
        val network = InMemoryNetwork()
        val (notes, devices) = shareNotes(work, network, "bob" to Role.EDITOR)
        val (ada, bob) = devices
        exchange(ada, bob)
        val store = InMemoryMailboxStore()
        ada.rename(notes, "Waves")
        advanceUntilIdle()
        assertEquals("Waves", bob.title(notes))
        assertEquals(0, visit(ada, store).left)
        assertEquals(0, store.recordsPut)
        assertEquals(emptySet(), assertNotNull(ada.engine.mailboxOf(notes)).leftFor)
    }

    @Test
    fun theMailboxesOfAnotherVersionOrAnotherAccessAreOthers() = syncTest { work ->
        val (notes, devices) = shareNotes(work, InMemoryNetwork(), "bob" to Role.EDITOR)
        val (ada, _) = devices
        val key = assertNotNull(ada.shared.stateOf(notes)?.key)
        assertNotEquals(key.tag, key.mailbox().id)
        assertNotEquals(key.mailbox().id, DocumentKey.generate().mailbox().id)
    }

    @Test
    fun theCursorsAreKeptInFormat1AndAValueNotReadIsNeverWrittenOver() = runTest {
        val store = KeyValueDocumentStore(InMemoryKeyValueStorage(), scope = backgroundScope)
        val cursors = mapOf("box" to MailboxCursor(read = 7, acknowledged = 5, rereads = listOf(6), reader = "00ff", operations = mapOf("doc" to mapOf("r" to 3L)), catalog = mapOf("r" to 2L), slots = mapOf("membership" to 4L)))
        PreferenceMailboxCursors(store).save(cursors)
        val loaded = PreferenceMailboxCursors(store).load().getValue("box")
        assertEquals(7, loaded.read)
        assertEquals(listOf(6L), loaded.rereads)
        assertEquals(mapOf("doc" to mapOf("r" to 3L)), loaded.operations)
        assertEquals(mapOf("membership" to 4L), loaded.slots)
        // As format 1 writes it
        store.setPreference(PreferenceMailboxCursors.DEFAULT_KEY, """{"version":1,"mailboxes":{"box":{"read":3,"reader":"ab","slots":{"membership":2}}}}""")
        assertEquals(3, PreferenceMailboxCursors(store).load().getValue("box").read)
        // A newer format, or damaged: left as it is, the cursors in memory
        for (kept in listOf("""{"version":2,"mailboxes":{}}""", "{not json")) {
            store.setPreference(PreferenceMailboxCursors.DEFAULT_KEY, kept)
            val other = PreferenceMailboxCursors(store)
            assertEquals(emptyMap(), other.load())
            other.save(cursors)
            assertEquals(kept, store.preference(PreferenceMailboxCursors.DEFAULT_KEY))
            assertEquals(7, other.load().getValue("box").read)
        }
    }

    @Test
    fun randomBytesAreNeverARecordOrAnEntry() {
        val random = Random(11)
        repeat(200) {
            val bytes = random.nextBytes(random.nextInt(0, 300))
            runCatching { MailboxCodec.decode(bytes) }
            runCatching { MailboxCodec.decodeEntry(bytes) }
        }
        val record = MailboxRecord(listOf(OperationsEntry("doc", listOf(SealedOperation("r", 1, byteArrayOf(1), byteArrayOf(2)))), CatalogEntry(emptyList())))
        assertEquals(2, MailboxCodec.decode(MailboxCodec.encode(record)).entries.size)
    }

    // --- Phase 4: acknowledged and compacted ---

    private suspend fun Device.compacted(documentId: String): Map<String, Long> {
        val open = assertNotNull(documents.open(documentId))
        return open.compactedOperations().also { documents.close(open) }
    }

    @Test
    fun twoDevicesNeverOnlineTogetherCompactTheirLogsFromWhatEachSaysItHas() = syncTest { work ->
        val (notes, devices) = shareNotes(work, InMemoryNetwork(), "bob" to Role.EDITOR)
        val (ada, bob) = devices
        val store = InMemoryMailboxStore()
        ada.rename(notes, "Waves")
        val adaReplica = ada.replica()
        val before = ada.compacted(notes)[adaReplica] ?: 0L
        visit(ada, store)
        visit(bob, store)
        assertEquals("Waves", bob.title(notes))
        bob.rename(notes, "Optics")
        visit(bob, store)
        visit(ada, store)
        assertTrue((ada.compacted(notes)[adaReplica] ?: 0L) > before, "Ada compacted from what Bob said through the store")
        visit(bob, store)
        assertTrue((bob.compacted(notes)[adaReplica] ?: 0L) > before, "and Bob from what Ada said")
    }

    @Test
    fun versionsSignedByAnotherDeviceAreRefusedAndOldOnesChangeNothing() = syncTest { work ->
        val (notes, devices) = shareNotes(work, InMemoryNetwork(), "bob" to Role.EDITOR, "carl" to Role.EDITOR)
        val (ada, bob, carl) = devices
        val store = InMemoryMailboxStore()
        val key = assertNotNull(ada.engine.mailboxKeyOf(notes))
        val seal = RecordSeal(key)
        suspend fun putVersions(signer: DeviceIdentity, slotOf: String, signed: io.github.valerioisufi.pageboard.sync.protocol.SignedVersions) {
            val slot = key.slot(versionsSlot(slotOf))
            val records = listOf(seal.seal(RecordPlace.Slot(slot), MailboxCodec.encode(MailboxRecord(listOf(VersionsEntry(signed))))))
            val session = store.open()
            session.put(key.capability, slot, records, MailboxAuth.signPut(signer, key.capability, slot, records))
            session.close()
        }
        val adaReplica = ada.replica()
        ada.rename(notes, "Waves")
        // Carl says Bob has everything: in Bob's slot, or signed by Carl as Bob's
        val all = mapOf(notes to mapOf(adaReplica to 1_000L))
        putVersions(carl.identity, bob.device, io.github.valerioisufi.pageboard.sync.protocol.SignedVersions.sign(carl.identity, io.github.valerioisufi.pageboard.sync.protocol.Versions(notes, carl.device, all)))
        val visit = visit(ada, store)
        assertTrue(visit.refused >= 1)
        assertNull(ada.shared.stateOf(notes)?.versions?.get(bob.device)?.get(adaReplica)?.takeIf { it >= 1_000L }, "not taken for Bob")
        // Bob's own, then an older one of his replayed: the largest kept
        val bobs = io.github.valerioisufi.pageboard.sync.protocol.SignedVersions.sign(bob.identity, io.github.valerioisufi.pageboard.sync.protocol.Versions(notes, bob.device, mapOf(notes to mapOf(adaReplica to 3L))))
        putVersions(bob.identity, bob.device, bobs)
        visit(ada, store)
        assertEquals(3L, ada.shared.stateOf(notes)?.versions?.get(bob.device)?.get(adaReplica))
        putVersions(bob.identity, bob.device, io.github.valerioisufi.pageboard.sync.protocol.SignedVersions.sign(bob.identity, io.github.valerioisufi.pageboard.sync.protocol.Versions(notes, bob.device, mapOf(notes to mapOf(adaReplica to 1L)))))
        visit(ada, store)
        assertEquals(3L, ada.shared.stateOf(notes)?.versions?.get(bob.device)?.get(adaReplica))
    }

    @Test
    fun theStoreDropsWhatEveryReaderTookAndNothingBefore() = syncTest { work ->
        val network = InMemoryNetwork()
        val (notes, devices) = shareNotes(work, network, "bob" to Role.EDITOR, "carl" to Role.EDITOR)
        val (ada, bob, carl) = devices
        var now = 1_000_000L
        val day = 24 * 60 * 60 * 1000L
        val store = InMemoryMailboxStore(clock = { now })
        // Every member reads once (and settles historical commit records): three readers
        repeat(2) { listOf(ada, bob, carl).forEach { visit(it, store) } }
        ada.rename(notes, "Waves")
        visit(ada, store)
        val left = store.logRecordCount()
        visit(bob, store)
        assertEquals(left, store.logRecordCount(), "Carl has not taken it yet")
        visit(carl, store)
        visit(ada, store)
        assertTrue(store.logRecordCount() < left, "taken by every reader: dropped")

        // Carl silent: what Ada leaves later waits for him, until he is forgotten
        now += 20 * day
        ada.rename(notes, "Optics")
        visit(ada, store)
        visit(bob, store)
        visit(ada, store)
        val held = store.logRecordCount()
        assertEquals("Optics", bob.title(notes))
        now += 11 * day
        visit(bob, store)
        visit(ada, store)
        assertTrue(store.logRecordCount() < held, "Carl silent for the retention, forgotten: dropped")
    }

    @Test
    fun aRecordWaitingOnADeviceHoldsItsAcknowledgmentBack() = syncTest { work ->
        val network = InMemoryNetwork()
        val (notes, devices) = shareNotes(work, network, "bob" to Role.EDITOR)
        val (ada, bob) = devices
        val store = InMemoryMailboxStore()
        listOf(ada, bob).forEach { visit(it, store) }
        // A device Bob does not know leaves a change (as Dan, admitted while Bob is away)
        val dan = Device("dan", work, this, network)
        dan.library.start()
        dan.join(assertNotNull(ada.engine.invite(notes, "Notes", Role.EDITOR, addresses = mapOf(MEMORY to "ada"))))
        advanceUntilIdle()
        exchange(ada, dan)
        ada.offline()
        dan.offline()
        advanceUntilIdle()
        val key = assertNotNull(bob.engine.mailboxKeyOf(notes))
        val older = assertNotNull(bob.shared.stateOf(notes)?.membership)
        dan.rename(notes, "Dan's")
        visit(dan, store)
        val slot = key.slot(MEMBERSHIP_SLOT)
        val staleRecord = listOf(RecordSeal(key).seal(RecordPlace.Slot(slot), MailboxCodec.encode(MailboxRecord(listOf(MembershipEntry(older))))))
        val session = store.open()
        session.put(key.capability, slot, staleRecord, MailboxAuth.signPut(ada.identity, key.capability, slot, staleRecord))
        session.close()
        visit(bob, store)
        visit(ada, store)
        assertEquals("Dan's", ada.title(notes))
        val waiting = store.logRecordCount()
        visit(dan, store)
        visit(bob, store)
        // Bob takes it now (Ada left the membership again): acknowledged, dropped
        assertEquals("Dan's", bob.title(notes))
        visit(ada, store)
        visit(dan, store)
        visit(bob, store)
        assertTrue(store.logRecordCount() < waiting)
    }

    // --- Phase 5: documents new to a device ---

    /** Ada's course shared with Bob and Carl, every device connected once, then all offline. */
    private suspend fun TestScope.shareCourse(work: CoroutineScope): Pair<String, List<Device>> {
        val network = InMemoryNetwork()
        val devices = listOf("ada", "bob", "carl").map { Device(it, work, this, network) }
        val (ada) = devices
        devices.forEach { it.library.start() }
        assertTrue(ada.store.createFolder("Course", null))
        val course = ada.store.folders.first().single().id
        val spaceId = assertNotNull(ada.engine.shareSpace(course))
        for (other in devices.drop(1)) {
            other.join(assertNotNull(ada.engine.invite(spaceId, "Course", Role.EDITOR, addresses = mapOf(MEMORY to "ada"))), SpaceRoot.NewFolder)
            advanceUntilIdle()
            exchange(ada, other)
        }
        devices.forEach { it.offline() }
        advanceUntilIdle()
        return spaceId to devices
    }

    @Test
    fun aDocumentBroughtIntoAFolderReachesADeviceOffline() = syncTest { work ->
        val (spaceId, devices) = shareCourse(work)
        val (ada, bob) = devices
        val store = InMemoryMailboxStore()
        val course = assertNotNull(ada.library.spaces().single { it.id == spaceId }.rootFolderId)
        val notes = ada.store.createDocument("Notes", folderId = course)
        ada.rename(notes.id, "Waves")
        advanceUntilIdle()
        visit(ada, store)
        visit(bob, store)
        assertEquals(ada.snapshot(notes.id), bob.snapshot(notes.id))
        // And one Bob brings in: he may give it
        val bobRoot = assertNotNull(bob.library.spaces().single().rootFolderId)
        val bobs = bob.store.createDocument("Bob's", folderId = bobRoot)
        advanceUntilIdle()
        visit(bob, store)
        visit(ada, store)
        assertEquals(bob.snapshot(bobs.id), ada.snapshot(bobs.id))
    }

    @Test
    fun aSnapshotSignedByAMemberWhoMayNotGiveItIsRefused() = syncTest { work ->
        val (spaceId, devices) = shareCourse(work)
        val (ada, bob, carl) = devices
        val store = InMemoryMailboxStore()
        val course = assertNotNull(ada.library.spaces().single { it.id == spaceId }.rootFolderId)
        val notes = ada.store.createDocument("Notes", folderId = course)
        advanceUntilIdle()
        // Carl gives a document of his own as Ada's notes, before Ada leaves hers
        val fake = ada.snapshot(notes.id).copy(title = "Carl's fake")
        val key = assertNotNull(carl.engine.mailboxKeyOf(spaceId))
        val signed = io.github.valerioisufi.pageboard.sync.protocol.SignedSnapshot.sign(carl.identity, notes.id, SyncCodec.encode(Snapshot(fake)))
        val session = store.open()
        session.put(key.capability, null, listOf(RecordSeal(key).seal(RecordPlace.Log, MailboxCodec.encode(MailboxRecord(listOf(SnapshotEntry(signed)))))))
        session.close()
        // Bob reads it first: the document is not in his folder yet, it waits
        visit(bob, store)
        visit(ada, store)
        val visit = visit(bob, store)
        assertEquals("Notes", bob.title(notes.id))
        assertTrue(visit.refused >= 1, "$visit")
    }

    @Test
    fun aLargeDocumentComesInPartsAndWaitsForTheOnesMissing() = syncTest { work ->
        val (spaceId, devices) = shareCourse(work)
        val (ada, bob) = devices
        val store = InMemoryMailboxStore()
        val course = assertNotNull(ada.library.spaces().single { it.id == spaceId }.rootFolderId)
        // A title of 3 MB: the snapshot and the operation in parts
        val large = "x".repeat(3 * 1024 * 1024)
        val notes = ada.store.createDocument("Notes", folderId = course)
        ada.rename(notes.id, large)
        advanceUntilIdle()
        visit(ada, store)
        visit(bob, store)
        assertEquals(large, bob.title(notes.id))

        // Parts left by hand, one missing: the document waits for it
        val other = ada.store.createDocument("Other", folderId = course)
        advanceUntilIdle()
        val key = assertNotNull(ada.engine.mailboxKeyOf(spaceId))
        val seal = RecordSeal(key)
        val snapshot = ada.snapshot(other.id).copy(title = large)
        val entry = MailboxCodec.encodeEntry(SnapshotEntry(io.github.valerioisufi.pageboard.sync.protocol.SignedSnapshot.sign(ada.identity, other.id, SyncCodec.encode(Snapshot(snapshot)))))
        val size = MailboxSync.PART_SIZE
        val pieces = (entry.indices step size).map { entry.copyOfRange(it, minOf(it + size, entry.size)) }
        assertTrue(pieces.size >= 3)
        suspend fun put(index: Int) {
            val records = listOf(seal.seal(RecordPlace.Log, MailboxCodec.encode(MailboxRecord(listOf(PartEntry("e1", index, pieces.size, pieces[index]))))))
            val session = store.open()
            session.put(key.capability, null, records, MailboxAuth.signPut(ada.identity, key.capability, null, records))
            session.close()
        }
        // The catalog change that brought it in, as Ada leaves it; then every part but one
        val spaceKey = assertNotNull(ada.engine.connectionKeys().firstOrNull { it.first == spaceId }?.second)
        val adaReplica = ada.replica()
        val catalog = ada.library.operationsAfter(spaceId, emptyMap()).filter { it.id.replica == adaReplica }.map { operation ->
            val id = operation.id
            OperationSeal(spaceKey).seal(id.replica, id.sequence, OperationProof.signCatalog(ada.identity, spaceId, id.replica, id.sequence, SyncCodec.encodeCatalogOperation(operation)))
        }
        val catRecords = listOf(seal.seal(RecordPlace.Log, MailboxCodec.encode(MailboxRecord(listOf(CatalogEntry(catalog))))))
        val session = store.open()
        session.put(key.capability, null, catRecords, MailboxAuth.signPut(ada.identity, key.capability, null, catRecords))
        session.close()
        pieces.indices.filter { it != 1 }.forEach { put(it) }
        assertTrue(visit(bob, store).waiting >= 1, "the parts wait for the missing one")
        assertNull(bob.store.documents.first().firstOrNull { it.id == other.id })
        assertTrue(visit(bob, store).waiting >= 1, "read again")
        put(1)
        visit(bob, store)
        assertEquals(large, bob.title(other.id))
    }

    // --- Phase 6: the protocol of a store over a channel ---

    /** Serves [store] as the store service does, on the channels [channels] gives, a session each (the token [token]). */
    private fun CoroutineScope.serve(store: InMemoryMailboxStore, token: String, answer: (StoreFrame) -> ByteArray? = { null }): suspend () -> io.github.valerioisufi.pageboard.sync.protocol.SyncChannel = {
        val (device, served) = io.github.valerioisufi.pageboard.sync.protocol.InMemoryChannel.pair()
        launch {
            val open = served.receive(1024)?.let { StoreFrame.decode(it) }
            if (open?.t != "open" || open.token != token) {
                served.send(StoreFrame("refused", reason = "token").encode())
                served.close()
                return@launch
            }
            served.send(StoreFrame("done").encode())
            val session = store.open()
            while (true) {
                val frame = served.receive(8 * 1024 * 1024)?.let { StoreFrame.decode(it) } ?: break
                answer(frame)?.let { served.send(it); continue }
                val auth = frame.key?.let { key -> frame.sig?.let { sig -> MailboxAuth(key, sig) } }
                val reply = when (frame.t) {
                    "put" -> when (val result = session.put(frame.cap!!, frame.slot, frame.records!!.map { it.b }, auth)) {
                        is PutResult.Stored -> StoreFrame("stored", positions = result.positions)
                        PutResult.Full -> StoreFrame("full")
                        is PutResult.Refused -> StoreFrame("refused", reason = result.reason)
                    }
                    "fetch" -> session.fetch(frame.cap!!, frame.after!!, frame.max!!.toInt()).let { fetched ->
                        StoreFrame("records", records = fetched.records.map { StoreFrameRecord(it.bytes, it.position, it.slot) }, oldest = fetched.oldest, latest = fetched.latest)
                    }
                    "ack" -> StoreFrame("done").also { session.ack(frame.cap!!, frame.reader!!, frame.position!!, auth, frame.members) }
                    "policy" -> {
                        val policy = MailboxPolicy(
                            baseCapability = frame.baseCap!!,
                            version = frame.version!!,
                            owner = frame.key!!,
                            writers = frame.writers!!,
                            memberHashes = frame.memberHashes!!,
                            slotOwners = frame.slotOwners!!,
                            signature = frame.sig!!
                        )
                        if (session.setPolicy(frame.cap!!, policy)) StoreFrame("done") else StoreFrame("refused", reason = "policy")
                    }
                    else -> break
                }
                served.send(reply.encode())
            }
            served.close()
        }
        device
    }

    @Test
    fun twoDevicesMeetThroughAStoreOverAChannel() = syncTest { work ->
        val (notes, devices) = shareNotes(work, InMemoryNetwork(), "bob" to Role.EDITOR)
        val (ada, bob) = devices
        val memory = InMemoryMailboxStore()
        val store = ChannelMailboxStore("secret", connect = work.serve(memory, "secret"))
        ada.rename(notes, "Waves")
        visit(ada, store)
        visit(bob, store)
        assertEquals("Waves", bob.title(notes))
        assertTrue(memory.recordCount() > 0)
        // Another token: refused, nothing taken
        val other = ChannelMailboxStore("guess", connect = work.serve(memory, "secret"))
        assertTrue(runCatching { bob.engine.visit(other) }.exceptionOrNull() is io.github.valerioisufi.pageboard.sync.protocol.SyncException)
    }

    @Test
    fun aStoreAnsweringOutsideItsProtocolEndsTheVisitNeverTheEngine() = syncTest { work ->
        val (notes, devices) = shareNotes(work, InMemoryNetwork(), "bob" to Role.EDITOR)
        val (ada, bob) = devices
        val memory = InMemoryMailboxStore()
        ada.rename(notes, "Waves")
        visit(ada, ChannelMailboxStore("secret", connect = work.serve(memory, "secret")))
        val random = Random(9)
        val answers = listOf<(StoreFrame) -> ByteArray?>(
            // Random bytes; another kind; records it was not asked for; more than asked
            { random.nextBytes(200) },
            { if (it.t == "fetch") StoreFrame("stored", positions = listOf(1)).encode() else null },
            { if (it.t == "fetch") StoreFrame("records", records = listOf(StoreFrameRecord(ByteArray(2000), p = 0)), oldest = 1, latest = 1).encode() else null },
            { if (it.t == "fetch") StoreFrame("records", records = List(6) { i -> StoreFrameRecord(ByteArray(1_000_000), p = i + 1L) }, oldest = 1, latest = 6).encode() else null }
        )
        for (answer in answers) {
            val store = ChannelMailboxStore("secret", connect = work.serve(memory, "secret", answer))
            assertTrue(runCatching { bob.engine.visit(store) }.exceptionOrNull() is io.github.valerioisufi.pageboard.sync.protocol.SyncException)
            advanceUntilIdle()
        }
        // The engine goes on
        visit(bob, ChannelMailboxStore("secret", connect = work.serve(memory, "secret")))
        assertEquals("Waves", bob.title(notes))
    }

    // --- Phase 7: when the visits are made ---

    @Test
    fun theVisitsAreMadeAtTheStartPeriodicallyWhileAMemberIsAwayAndWhenAsked() = syncTest { work ->
        val (notes, devices) = shareNotes(work, InMemoryNetwork(), "bob" to Role.EDITOR)
        val (ada, _) = devices
        val store = InMemoryMailboxStore()
        val changes = kotlinx.coroutines.flow.MutableStateFlow(0)
        val visits = MailboxVisits(ada.engine, store, work, changes, firstDelayMs = 1_000, foregroundPeriodMs = 60_000, backgroundPeriodMs = 600_000, quietMs = 2_000)
        visits.start()
        runCurrent()
        assertEquals(0, store.sessions)
        advanceTimeBy(1_500)
        assertEquals(1, store.sessions, "after the first round of connections")
        assertEquals(1, assertNotNull(visits.last.value).offline, "Bob is away")
        advanceTimeBy(60_500)
        assertEquals(2, store.sessions, "every period while a member is away")
        // A change settled: a visit
        ada.rename(notes, "Waves")
        changes.value = 1
        advanceTimeBy(2_500)
        assertEquals(3, store.sessions)
        // The foreground; then the background, less often
        visits.visitSoon()
        advanceTimeBy(100)
        assertEquals(4, store.sessions)
        visits.inBackground(true)
        advanceTimeBy(120_000)
        assertEquals(4, store.sessions, "the period of the background")
        // The store not reachable: said, and the engine goes on
        store.reachable = false
        assertNull(visits.beforeBackground())
        assertNotNull(visits.failure.value)
        store.reachable = true
        assertNotNull(visits.beforeBackground())
        assertNull(visits.failure.value)
        visits.stop()
    }

    @Test
    fun withEveryMemberConnectedTheVisitsAreNotPeriodic() = syncTest { work ->
        val (_, devices) = shareNotes(work, InMemoryNetwork(), "bob" to Role.EDITOR)
        val (ada, bob) = devices
        exchange(ada, bob)
        val store = InMemoryMailboxStore()
        val visits = MailboxVisits(ada.engine, store, work, firstDelayMs = 1_000, foregroundPeriodMs = 60_000)
        visits.start()
        advanceTimeBy(1_500)
        assertEquals(1, store.sessions)
        assertEquals(0, assertNotNull(visits.last.value).offline)
        advanceTimeBy(600_000)
        assertEquals(1, store.sessions)
        visits.stop()
    }

    @Test
    fun aSenderVisitingRepeatedlyNeverDeletesUnreadRecordsForAnOfflineMember() = syncTest { work ->
        val (notes, devices) = shareNotes(work, InMemoryNetwork(), "bob" to Role.EDITOR)
        val (ada, bob) = devices
        val store = InMemoryMailboxStore()
        // Ada changes and visits multiple times while Bob has NEVER visited the store yet
        ada.rename(notes, "First edit offline")
        assertTrue(visit(ada, store).left > 0)
        ada.rename(notes, "Second edit offline")
        assertTrue(visit(ada, store).left > 0)
        // Re-visiting repeatedly as Ada must never sweep records before Bob arrives
        repeat(3) { visit(ada, store) }
        assertTrue(store.logRecordCount() >= 2, "unread records must survive repeated sender visits")
        visit(bob, store)
        assertEquals("Second edit offline", bob.title(notes))
        assertEquals(ada.snapshot(notes), bob.snapshot(notes))
    }

    @Test
    fun aReaderCannotFillTheLogOverwriteSlotsOrFloodReaders() = syncTest { work ->
        val (notes, devices) = shareNotes(work, InMemoryNetwork(), "bob" to Role.EDITOR, "carl" to Role.READER)
        val (ada, bob, carl) = devices
        val store = InMemoryMailboxStore()
        // Ada changes & visits once, publishing the mailbox policy restricting writes & slots
        ada.rename(notes, "Owner update")
        assertTrue(visit(ada, store).left > 0)

        val key = assertNotNull(carl.engine.mailboxKeyOf(notes))
        val seal = RecordSeal(key)
        val session = store.open()
        // 1. Reader cannot write to the mailbox log
        val spamLog = listOf(seal.seal(RecordPlace.Log, MailboxCodec.encode(MailboxRecord(listOf(CatalogEntry(emptyList()))))))
        assertTrue(session.put(key.capability, null, spamLog, MailboxAuth.signPut(carl.identity, key.capability, null, spamLog)) is PutResult.Refused)
        // 2. Reader cannot overwrite MEMBERSHIP_SLOT
        val memSlot = key.slot(MEMBERSHIP_SLOT)
        val fakeMem = listOf(seal.seal(RecordPlace.Slot(memSlot), MailboxCodec.encode(MailboxRecord(listOf(MembershipEntry(assertNotNull(carl.shared.stateOf(notes)?.membership)))))))
        assertTrue(session.put(key.capability, memSlot, fakeMem, MailboxAuth.signPut(carl.identity, key.capability, memSlot, fakeMem)) is PutResult.Refused)
        // 3. Reader cannot overwrite Bob's versions slot
        val bobVerSlot = key.slot(versionsSlot(bob.device))
        val fakeVer = listOf(seal.seal(RecordPlace.Slot(bobVerSlot), MailboxCodec.encode(MailboxRecord(listOf(VersionsEntry(io.github.valerioisufi.pageboard.sync.protocol.SignedVersions.sign(carl.identity, io.github.valerioisufi.pageboard.sync.protocol.Versions(notes, carl.device, emptyMap()))))))))
        assertTrue(session.put(key.capability, bobVerSlot, fakeVer, MailboxAuth.signPut(carl.identity, key.capability, bobVerSlot, fakeVer)) is PutResult.Refused)
        session.close()

        // Normal visits by Carl & Bob still succeed cleanly
        visit(carl, store)
        assertEquals("Owner update", carl.title(notes))
        visit(bob, store)
        assertEquals("Owner update", bob.title(notes))
    }

    @Test
    fun packDoesNotDropAnEntryWhoseEstimateExceedsBudgetButEncodedFitsAndRereadsCoverMaxParts() = syncTest { work ->
        assertTrue(MailboxSync.MAX_REREADS >= MailboxSync.MAX_PARTS, "MAX_REREADS (${MailboxSync.MAX_REREADS}) must cover MAX_PARTS (${MailboxSync.MAX_PARTS})")
        val (notes, devices) = shareNotes(work, InMemoryNetwork(), "bob" to Role.EDITOR)
        val (ada, _) = devices
        // Construct many tiny SealedOperations whose estimated sizeOf (+32 per op) exceeds RECORD_BUDGET while CBOR stays under RECORD_BUDGET
        val smallOps = (1L..16_000L).map { seq ->
            SealedOperation("r", seq, byteArrayOf(1), byteArrayOf(2))
        }
        val entry = OperationsEntry(notes, smallOps)
        val encoded = MailboxCodec.encodeEntry(entry)
        assertTrue(encoded.size <= MailboxSync.RECORD_BUDGET, "encoded size ${encoded.size} fits in RECORD_BUDGET ${MailboxSync.RECORD_BUDGET}")
        val methodPacked = MailboxSync(object : MailboxSync.Host {
            override val identity = ada.identity
            override val sharing get() = error("unused")
            override val spaceSharing get() = null
            override val spaces get() = null
            override val intake get() = error("unused")
            override val documents get() = error("unused")
            override suspend fun replica() = ada.replica()
            override suspend fun formerReplicas() = emptySet<String>()
            override suspend fun receiving(documentId: String) = null
            override suspend fun membershipAdopted(sharingId: String, space: Boolean) = Unit
            override suspend fun catalogTaken(spaceId: String, operations: List<io.github.valerioisufi.pageboard.store.space.CatalogOperation>) = Unit
            override suspend fun accessMembershipLearned(documentId: String, message: AccessMembership) = Unit
            override suspend fun connectedDevices(sharingId: String, space: Boolean) = emptySet<String>()
            override suspend fun isAnchored(documentId: String, via: String?, membership: io.github.valerioisufi.pageboard.sync.protocol.Membership, owner: String, placement: io.github.valerioisufi.pageboard.sync.protocol.Placement?) = false
            override suspend fun adopt(snapshot: DocumentSnapshot, base: Map<String, Long>) = false
            override suspend fun compact(documentId: String) = Unit
        }, ada.cursors).pack(listOf(entry to {}))
        assertEquals(1, methodPacked.size)
        assertEquals(1, methodPacked.single().size)
    }

    private companion object {
        const val MEMORY = "memory"
    }
}
