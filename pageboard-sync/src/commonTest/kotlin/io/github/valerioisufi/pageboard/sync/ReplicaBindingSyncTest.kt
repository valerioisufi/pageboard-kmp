package io.github.valerioisufi.pageboard.sync

import io.github.valerioisufi.pageboard.model.Page
import io.github.valerioisufi.pageboard.model.change.AddPage
import io.github.valerioisufi.pageboard.model.change.DocumentChange
import io.github.valerioisufi.pageboard.model.change.DocumentSession
import io.github.valerioisufi.pageboard.model.change.DocumentSnapshot
import io.github.valerioisufi.pageboard.model.change.RenameDocument
import io.github.valerioisufi.pageboard.model.change.snapshot
import io.github.valerioisufi.pageboard.store.InMemoryKeyValueStorage
import io.github.valerioisufi.pageboard.store.KeyValueDocumentStore
import io.github.valerioisufi.pageboard.store.OpenDocuments
import io.github.valerioisufi.pageboard.store.space.SpaceLibrary
import io.github.valerioisufi.pageboard.sync.protocol.Capability
import io.github.valerioisufi.pageboard.sync.protocol.DeviceIdentity
import io.github.valerioisufi.pageboard.sync.protocol.DocumentKey
import io.github.valerioisufi.pageboard.sync.protocol.Grant
import io.github.valerioisufi.pageboard.sync.protocol.InMemoryNetwork
import io.github.valerioisufi.pageboard.sync.protocol.Invitation
import io.github.valerioisufi.pageboard.sync.protocol.Member
import io.github.valerioisufi.pageboard.sync.protocol.Membership
import io.github.valerioisufi.pageboard.sync.protocol.MembershipKind
import io.github.valerioisufi.pageboard.sync.protocol.Replica
import io.github.valerioisufi.pageboard.sync.protocol.Role
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest

/**
 * Synchronization with replicas derived from device keys (`docs/plans/replica-from-device-key.md`,
 * phase 2): store binding checks, updates from pre-existing UUID replicas (live and mailbox),
 * reinstalled stores, dual-replica bounds, and anti-spoofing across accesses.
 */
class ReplicaBindingSyncTest {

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

    private object NoFiles : ResourceFiles {
        override fun read(path: String): ByteArray? = null
        override fun write(bytes: ByteArray, extension: String): String? = null
    }

    private class Device(
        val name: String,
        private val scope: CoroutineScope,
        test: TestScope,
        network: InMemoryNetwork,
        val storage: InMemoryKeyValueStorage = InMemoryKeyValueStorage(),
        val identity: DeviceIdentity = DeviceIdentity.generate(),
        bindOnStart: Boolean = true
    ) {
        init {
            if (bindOnStart) {
                storage.set(
                    "pageboard.index",
                    """{"replicaId":"${Replica.of(identity.publicKey)}","identitySlot":"${DeviceIdentity.DEFAULT_SLOT}"}"""
                )
            }
        }

        val store = KeyValueDocumentStore(storage, scope = scope)
        val documents = OpenDocuments(store, StandardTestDispatcher(test.testScheduler), scope)
        val shared = StoreSharedDocuments(store, documents)
        val cursors = PreferenceMailboxCursors(store)
        val library: SpaceLibrary = SpaceLibrary(store, store, scope, keptApart = { spaceId, documentId, _ -> engine.keepsApart(spaceId, documentId) })
        var engine: SyncEngine = newEngine()
        val transport = network.transport(name)

        private fun newEngine() = SyncEngine(
            documents, shared, scope, { name }, NoFiles, keepAliveMs = 0,
            identity = identity, spaces = library, mailboxCursors = cursors
        )

        val device: String get() = engine.device

        init {
            scope.launch { transport.incoming.collect { engine.accept(it) } }
        }

        suspend fun restartBound(slotProvider: (String) -> DeviceIdentity) {
            engine.stop()
            store.flush()
            val bound = StoreIdentity.of(store, slotProvider)
            engine = SyncEngine(
                documents, shared, scope, { name }, NoFiles, keepAliveMs = 0,
                identity = bound, spaces = library, mailboxCursors = cursors
            )
        }

        suspend fun share(documentId: String, title: String, role: Role = Role.EDITOR): Invitation =
            assertNotNull(engine.invite(documentId, title, role, addresses = mapOf("memory" to name)))

        suspend fun join(invitation: Invitation, address: String, root: SpaceRoot? = null) {
            if (root != null) engine.joinSpace(invitation, root) else engine.join(invitation)
            engine.connect(transport.connect(address), invitation.documentId, invitation.key)
        }

        suspend fun connectTo(address: String) {
            val connected = engine.peers.value.mapTo(HashSet()) { it.documentId }
            for ((id, key) in engine.connectionKeys().distinctBy { it.first }) {
                if (id !in connected) engine.connect(transport.connect(address), id, key)
            }
        }

        suspend fun change(documentId: String, block: (DocumentSession) -> DocumentChange?) {
            val open = assertNotNull(documents.open(documentId))
            open.edit { session -> block(session)?.let { session.submit(it) } }
            documents.close(open)
        }

        suspend fun snapshot(documentId: String): DocumentSnapshot {
            val open = assertNotNull(documents.open(documentId))
            return open.edit { it.document.snapshot() }.also { documents.close(open) }
        }
    }

    @Test
    fun syncEngineRefusesAnUnboundStore() = syncTest { work ->
        val network = InMemoryNetwork()
        val ada = Device("ada", work, this, network, bindOnStart = false)
        val doc = ada.store.createDocument("Notes")

        val inviteError = assertFailsWith<IllegalStateException> { ada.share(doc.id, "Notes") }
        assertTrue("StoreIdentity" in inviteError.message.orEmpty(), inviteError.message)

        val visitError = assertFailsWith<IllegalStateException> { ada.engine.visit(InMemoryMailboxStore()) }
        assertTrue("StoreIdentity" in visitError.message.orEmpty(), visitError.message)
    }

    @Test
    fun preUpdateUuidOperationsAndNewDerivedOperationsBothSyncLiveAndThroughMailbox() = syncTest { work ->
        val network = InMemoryNetwork()
        val ada = Device("ada", work, this, network, bindOnStart = false)
        val bob = Device("bob", work, this, network, bindOnStart = false)
        val mailbox = InMemoryMailboxStore()

        val adaUuid = ada.store.replicaId()
        val bobUuid = bob.store.replicaId()
        assertFalse(Replica.isDerived(adaUuid))
        assertFalse(Replica.isDerived(bobUuid))

        // Shared before the update: legacy signed membership with UUID replicas, no deviceWritesUpTo
        val doc = ada.store.createDocument("Shared")
        bob.store.insertDocument(ada.store.loadDocument(doc.id)!!, null)
        // Record Bob's offline UUID op before updating (not yet seen by Ada)
        bob.change(doc.id) { AddPage.of(Page(orderKey = it.document.orderKeyAt(1))) }

        val key = DocumentKey.generate()
        val legacyJson = """{"documentId":"${doc.id}","owner":"${ada.device}","version":1,"epoch":1,""" +
            """"members":[""" +
            """{"device":"${ada.device}","replica":"$adaUuid","name":"Ada","role":"OWNER"},""" +
            """{"device":"${bob.device}","replica":"$bobUuid","name":"Bob","role":"EDITOR"}""" +
            """],"removed":[],"ended":false,"keyHash":"${key.hash}"}"""
        val signedLegacy = io.github.valerioisufi.pageboard.sync.protocol.SignedMembership(
            legacyJson.encodeToByteArray(),
            ada.identity.sign(legacyJson.encodeToByteArray())
        )
        val sharedState = SharingState(keys = listOf(EpochKey(1, key.encode())), owner = ada.device, membership = signedLegacy)
        ada.store.setSharingSecret(doc.id, sharedState.encode())
        bob.store.setSharingSecret(doc.id, sharedState.encode())

        // Both stores update and bind to their keys in DEFAULT_SLOT
        ada.restartBound { if (it == DeviceIdentity.DEFAULT_SLOT) ada.identity else DeviceIdentity.generate() }
        bob.restartBound { if (it == DeviceIdentity.DEFAULT_SLOT) bob.identity else DeviceIdentity.generate() }
        assertEquals(setOf(bobUuid), bob.store.formerReplicaIds())

        // After updating, Bob makes a new edit under his derived replica
        bob.change(doc.id) { RenameDocument("After update") }
        val bobVector = bob.store.versionVector(doc.id)
        assertEquals(1L, bobVector[bobUuid])
        assertEquals(1L, bobVector[Replica.of(bob.device)])

        // 1) Sync through mailbox (offline relay) without any new membership
        bob.engine.visit(mailbox)
        ada.engine.visit(mailbox)
        advanceUntilIdle()
        assertEquals("After update", ada.snapshot(doc.id).title)
        assertEquals(2, ada.snapshot(doc.id).pages.size, "pre-update UUID op reached Ada via mailbox")
        assertTrue(ada.engine.waitingOf(doc.id).isEmpty())

        // 2) Live edit after update: signed and accepted without re-sharing
        ada.engine.connect(ada.transport.connect("bob"), doc.id, key)
        advanceUntilIdle()
        bob.change(doc.id) { AddPage.of(Page(orderKey = it.document.orderKeyAt(2))) }
        advanceUntilIdle()
        assertEquals(3, ada.snapshot(doc.id).pages.size)
        assertEquals(bob.snapshot(doc.id).pages.map { it.data.id }, ada.snapshot(doc.id).pages.map { it.data.id })
    }

    @Test
    fun legacyDisagreementWaitsAsDevicesDisagreeWhileDerivedOperationsAreTaken() = syncTest { work ->
        val network = InMemoryNetwork()
        val ada = Device("ada", work, this, network, bindOnStart = false)
        val bob = Device("bob", work, this, network, bindOnStart = false)
        val carl = Device("carl", work, this, network)

        ada.store.replicaId()
        val bobUuid = bob.store.replicaId()
        val doc = ada.store.createDocument("Notes")
        val ownKey = DocumentKey.generate()
        val mallory = DeviceIdentity.generate()
        val adaLegacyJson = """{"documentId":"${doc.id}","owner":"${ada.device}","version":1,"epoch":1,""" +
            """"members":[""" +
            """{"device":"${ada.device}","replica":"","name":"Ada","role":"OWNER"},""" +
            """{"device":"${bob.device}","replica":"$bobUuid","name":"Bob","role":"EDITOR"}""" +
            """],"removed":[],"ended":false,"keyHash":"${ownKey.hash}"}"""
        val adaSigned = io.github.valerioisufi.pageboard.sync.protocol.SignedMembership(
            adaLegacyJson.encodeToByteArray(),
            ada.identity.sign(adaLegacyJson.encodeToByteArray())
        )

        // Learn Carl's space membership where Carl dishonestly names Mallory for bobUuid
        // AND puts Replica.of(bob.device) in Spoofer's Member.replica
        val spaceKey = DocumentKey.generate()
        val spaceMembership = Membership(
            "carl-space",
            carl.device,
            members = listOf(
                Member(carl.device, "", "Carl", Role.OWNER),
                Member(mallory.publicKey, bobUuid, "Mallory", Role.EDITOR),
                Member(DeviceIdentity.generate().publicKey, Replica.of(bob.device), "Spoofer", Role.EDITOR)
            ),
            kind = MembershipKind.SPACE,
            keyHash = spaceKey.hash
        ).signedBy(carl.identity)
        val ownState = SharingState(keys = listOf(EpochKey(1, ownKey.encode())), owner = ada.device, membership = adaSigned)
        val learnedAccess = DocumentAccess(
            own = ownState,
            learned = listOf(SharingState(owner = carl.device, membership = spaceMembership, space = "carl-space", learned = true))
        )
        ada.store.setSharingSecret(doc.id, learnedAccess.encode()!!.encode())
        bob.store.setSharingSecret(doc.id, ownState.encode())
        bob.store.insertDocument(ada.store.loadDocument(doc.id)!!, null)
        // Bob wrote a pre-update op under bobUuid before restarting
        bob.change(doc.id) { AddPage.of(Page(orderKey = it.document.orderKeyAt(1))) }

        // Both update & restart on the persisted state, keeping DEFAULT_SLOT identities
        ada.restartBound { if (it == DeviceIdentity.DEFAULT_SLOT) ada.identity else DeviceIdentity.generate() }
        bob.restartBound { if (it == DeviceIdentity.DEFAULT_SLOT) bob.identity else DeviceIdentity.generate() }
        bob.change(doc.id) { RenameDocument("Derived survives") }

        ada.engine.connect(ada.transport.connect("bob"), doc.id, ownKey)
        advanceUntilIdle()

        // Bob's old UUID op waits as DEVICES_DISAGREE, while Bob's derived op is taken despite Spoofer claiming Replica.of(bob)
        assertEquals(listOf(WaitingChanges.Reason.DEVICES_DISAGREE), ada.engine.waitingOf(doc.id).map { it.reason })
        assertEquals("Derived survives", ada.snapshot(doc.id).title)
        assertEquals(1, ada.snapshot(doc.id).pages.size, "conflicted legacy op did not apply")
    }

    @Test
    fun reinstalledStoreWithDefaultIdentityStillInSlotBecomesNewDeviceAndSyncs() = syncTest { work ->
        val network = InMemoryNetwork()
        val slots = mutableMapOf<String, DeviceIdentity>()
        val defaultBobIdentity = DeviceIdentity.generate().also { slots[DeviceIdentity.DEFAULT_SLOT] = it }

        val ada = Device("ada", work, this, network)
        val bobFirst = Device("bob-1", work, this, network, identity = defaultBobIdentity)

        val doc = ada.store.createDocument("Notes")
        val invite1 = ada.share(doc.id, "Notes")
        bobFirst.join(invite1, "ada")
        advanceUntilIdle()
        bobFirst.change(doc.id) { RenameDocument("From phone 1") }
        advanceUntilIdle()
        assertEquals("From phone 1", ada.snapshot(doc.id).title)

        // Simulating iOS reinstall: DEFAULT_SLOT still holds defaultBobIdentity,
        // but a brand new empty store opens and binds via StoreIdentity.of
        val bobReinstalledStorage = InMemoryKeyValueStorage()
        val bobReinstalledStore = KeyValueDocumentStore(bobReinstalledStorage, scope = work)
        val newBobIdentity = StoreIdentity.of(bobReinstalledStore) { slots.getOrPut(it) { DeviceIdentity.generate() } }
        assertNotEquals(DeviceIdentity.DEFAULT_SLOT, bobReinstalledStore.identitySlot())
        assertNotEquals(defaultBobIdentity.publicKey, newBobIdentity.publicKey)

        val bobReinstalled = Device(
            "bob-2", work, this, network,
            storage = bobReinstalledStorage, identity = newBobIdentity, bindOnStart = false
        )
        // New device joins (reusing invitation), makes changes, and Ada accepts immediately (not UNKNOWN_DEVICE)
        val invite2 = ada.share(doc.id, "Notes")
        bobReinstalled.join(invite2, "ada")
        advanceUntilIdle()
        assertEquals("From phone 1", bobReinstalled.snapshot(doc.id).title)

        bobReinstalled.change(doc.id) { RenameDocument("From phone 2") }
        advanceUntilIdle()
        assertEquals("From phone 2", ada.snapshot(doc.id).title)
        assertTrue(ada.engine.waitingOf(doc.id).isEmpty())

        // A third device joining later still receives phone 1's operation from Ada
        val cy = Device("cy", work, this, network)
        cy.join(invite2, "ada")
        advanceUntilIdle()
        assertEquals("From phone 2", cy.snapshot(doc.id).title)
    }

    @Test
    fun twoBoundStoresAreDistinctDevicesAndCompactionWaitsForBoth() = syncTest { work ->
        val network = InMemoryNetwork()
        val ada = Device("ada", work, this, network)
        val doc = ada.store.createDocument("Shared")
        val invitation = ada.share(doc.id, "Shared")

        val sharedSlots = mutableMapOf<String, DeviceIdentity>()
        val storeOne = KeyValueDocumentStore(InMemoryKeyValueStorage(), scope = work)
        val storeTwo = KeyValueDocumentStore(InMemoryKeyValueStorage(), scope = work)
        val idOne = StoreIdentity.of(storeOne) { sharedSlots.getOrPut(it) { DeviceIdentity.generate() } }
        val idTwo = StoreIdentity.of(storeTwo) { sharedSlots.getOrPut(it) { DeviceIdentity.generate() } }
        assertNotEquals(storeOne.replicaId(), storeTwo.replicaId())

        val devOneDocs = OpenDocuments(storeOne, StandardTestDispatcher(testScheduler), work)
        val devTwoDocs = OpenDocuments(storeTwo, StandardTestDispatcher(testScheduler), work)
        val engineOne = SyncEngine(devOneDocs, StoreSharedDocuments(storeOne, devOneDocs), work, { "One" }, NoFiles, keepAliveMs = 0, identity = idOne)
        val engineTwo = SyncEngine(devTwoDocs, StoreSharedDocuments(storeTwo, devTwoDocs), work, { "Two" }, NoFiles, keepAliveMs = 0, identity = idTwo)
        val trOne = network.transport("one").also { work.launch { it.incoming.collect { ch -> engineOne.accept(ch) } } }
        val trTwo = network.transport("two").also { work.launch { it.incoming.collect { ch -> engineTwo.accept(ch) } } }

        engineOne.join(invitation)
        engineOne.connect(trOne.connect("ada"), doc.id, invitation.key)
        engineTwo.join(invitation)
        engineTwo.connect(trTwo.connect("ada"), doc.id, invitation.key)
        advanceUntilIdle()
        assertEquals(3, ada.engine.memberships.value[doc.id]?.members?.size)

        // Engine two leaves before Ada makes an edit -> compaction must NOT remove Ada's operation
        engineTwo.stop()
        ada.change(doc.id) { RenameDocument("Pending for two") }
        advanceUntilIdle()
        assertTrue(ada.store.operationsAfter(doc.id, emptyMap()).isNotEmpty(), "kept until store two acknowledges")
    }

    @Test
    fun memberRemovedBoundsBothFormerUuidAndDerivedReplica() = syncTest { work ->
        val network = InMemoryNetwork()
        val ada = Device("ada", work, this, network)
        val bob = Device("bob", work, this, network, bindOnStart = false)
        val bobUuid = bob.store.replicaId()

        val doc = ada.store.createDocument("Notes")
        val key = DocumentKey.generate()
        val legacyJson = """{"documentId":"${doc.id}","owner":"${ada.device}","version":1,"epoch":1,""" +
            """"members":[""" +
            """{"device":"${ada.device}","replica":"","name":"Ada","role":"OWNER"},""" +
            """{"device":"${bob.device}","replica":"$bobUuid","name":"Bob","role":"EDITOR"}""" +
            """],"removed":[],"ended":false,"keyHash":"${key.hash}"}"""
        val signed = io.github.valerioisufi.pageboard.sync.protocol.SignedMembership(
            legacyJson.encodeToByteArray(),
            ada.identity.sign(legacyJson.encodeToByteArray())
        )
        ada.store.setSharingSecret(doc.id, SharingState(keys = listOf(EpochKey(1, key.encode())), owner = ada.device, membership = signed).encode())
        bob.store.insertDocument(ada.store.loadDocument(doc.id)!!, null)
        bob.store.setSharingSecret(doc.id, SharingState(keys = listOf(EpochKey(1, key.encode())), owner = ada.device, membership = signed).encode())

        bob.change(doc.id) { RenameDocument("Bob 1 (uuid)") }
        bob.restartBound { if (it == DeviceIdentity.DEFAULT_SLOT) bob.identity else DeviceIdentity.generate() }
        val bobDerived = Replica.of(bob.device)
        bob.change(doc.id) { RenameDocument("Bob 2 (derived)") }

        ada.engine.connect(ada.transport.connect("bob"), doc.id, key)
        advanceUntilIdle()
        assertEquals("Bob 2 (derived)", ada.snapshot(doc.id).title)

        // Ada removes Bob: both writesUpTo (bobUuid -> 1) and deviceWritesUpTo (derived -> 1) must be recorded!
        ada.engine.removeMember(doc.id, bob.device)
        val afterRemove = assertNotNull(ada.engine.memberships.value[doc.id])
        val removed = afterRemove.removed.single { it.device == bob.device }
        assertEquals(1L, removed.writesUpTo)
        assertEquals(1L, removed.deviceWritesUpTo)
        assertTrue(afterRemove.mayWrite(bobUuid, 1))
        assertFalse(afterRemove.mayWrite(bobUuid, 2))
        assertTrue(afterRemove.mayWrite(bobDerived, 1))
        assertFalse(afterRemove.mayWrite(bobDerived, 2))
    }

    @Test
    fun unsharedDocumentWithFormerUuidBroughtIntoSharedFolderSyncsWithoutUnknownDevice() = syncTest { work ->
        val network = InMemoryNetwork()
        val ada = Device("ada", work, this, network)
        val bob = Device("bob", work, this, network, bindOnStart = false)

        // Before updating, Bob creates a local unshared document under a random UUID
        val bobUuid = bob.store.replicaId()
        assertTrue(bob.store.createFolder("Folder", null))
        val bobLocalFolder = bob.store.folders.first().single().id
        val localDoc = bob.store.createDocument("Local", folderId = bobLocalFolder)
        bob.change(localDoc.id) { RenameDocument("Local before update") }

        // Bob updates & binds; shares a folder from Ada
        bob.restartBound { DeviceIdentity.generate() }
        assertEquals(setOf(bobUuid), bob.store.formerReplicaIds())
        bob.library.start()
        ada.library.start()

        assertTrue(ada.store.createFolder("Course", null))
        val adaFolder = ada.store.folders.first().single().id
        val spaceId = assertNotNull(ada.engine.shareSpace(adaFolder))
        val invite = ada.share(spaceId, "Course")
        bob.join(invite, "ada", SpaceRoot.Folder(bobLocalFolder))
        advanceUntilIdle()

        // Now Local (containing pre-update bobUuid history) is inside Course, and Bob makes a derived edit too
        bob.change(localDoc.id) { RenameDocument("Edited in shared folder") }
        advanceUntilIdle()
        ada.connectTo("bob")
        advanceUntilIdle()

        assertEquals("Edited in shared folder", ada.snapshot(localDoc.id).title)
        assertTrue(ada.engine.waitingOf(localDoc.id).isEmpty(), "unnamed former UUID ops travel inside snapshot without waiting")
    }

    @Test
    fun ownerSharingAfterUpdateIncludesFormerUuidAndMembersTakeBothReplicas() = syncTest { work ->
        val network = InMemoryNetwork()
        val ada = Device("ada", work, this, network, bindOnStart = false)
        val bob = Device("bob", work, this, network)

        val adaUuid = ada.store.replicaId()
        val doc = ada.store.createDocument("Notes")
        ada.change(doc.id) { RenameDocument("Before update") }

        ada.restartBound { DeviceIdentity.generate() }
        assertEquals(setOf(adaUuid), ada.store.formerReplicaIds())

        val invite = ada.share(doc.id, "Notes")
        val ownerMember = assertNotNull(ada.engine.memberships.value[doc.id]?.memberOf(ada.device))
        assertEquals(adaUuid, ownerMember.replica)

        bob.join(invite, "ada")
        advanceUntilIdle()
        ada.change(doc.id) { RenameDocument("After update") }
        advanceUntilIdle()
        assertEquals("After update", bob.snapshot(doc.id).title)
    }

    @Test
    fun grantRevocationAndLeavingSpaceBoundBothDerivedAndFormerReplicas() = syncTest { work ->
        val network = InMemoryNetwork()
        val ada = Device("ada", work, this, network)
        val bob = Device("bob", work, this, network, bindOnStart = false)
        val bobUuid = bob.store.replicaId()

        val doc = ada.store.createDocument("Shared")
        val key = DocumentKey.generate()
        val legacyJson = """{"documentId":"${doc.id}","owner":"${ada.device}","version":1,"epoch":1,""" +
            """"members":[""" +
            """{"device":"${ada.device}","replica":"","name":"Ada","role":"OWNER"},""" +
            """{"device":"${bob.device}","replica":"$bobUuid","name":"Bob","role":"EDITOR"}""" +
            """],"removed":[],"ended":false,"keyHash":"${key.hash}","grants":[{"capability":"${Capability.SHARE_INSIDE}","devices":["${bob.device}"]}]}"""
        val signed = io.github.valerioisufi.pageboard.sync.protocol.SignedMembership(
            legacyJson.encodeToByteArray(),
            ada.identity.sign(legacyJson.encodeToByteArray())
        )
        ada.store.setSharingSecret(doc.id, SharingState(keys = listOf(EpochKey(1, key.encode())), owner = ada.device, membership = signed).encode())
        bob.store.insertDocument(ada.store.loadDocument(doc.id)!!, null)
        bob.store.setSharingSecret(doc.id, SharingState(keys = listOf(EpochKey(1, key.encode())), owner = ada.device, membership = signed).encode())

        bob.change(doc.id) { RenameDocument("Bob 1 (uuid)") }
        bob.restartBound { if (it == DeviceIdentity.DEFAULT_SLOT) bob.identity else DeviceIdentity.generate() }
        val bobDerived = Replica.of(bob.device)
        bob.change(doc.id) { RenameDocument("Bob 2 (derived)") }

        ada.engine.connect(ada.transport.connect("bob"), doc.id, key)
        advanceUntilIdle()

        ada.engine.setGrants(doc.id, emptyList())
        val after = assertNotNull(ada.engine.memberships.value[doc.id])
        val upTo = after.grantsOf(Capability.SHARE_INSIDE).single().upTo
        assertEquals(1L, upTo[bobUuid])
        assertEquals(1L, upTo[bobDerived])
    }
}
