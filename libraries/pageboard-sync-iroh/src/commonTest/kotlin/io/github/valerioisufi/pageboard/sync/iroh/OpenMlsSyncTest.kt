package io.github.valerioisufi.pageboard.sync.iroh

import io.github.valerioisufi.pageboard.model.change.RenameDocument
import io.github.valerioisufi.pageboard.model.change.snapshot
import io.github.valerioisufi.pageboard.store.InMemoryKeyValueStorage
import io.github.valerioisufi.pageboard.store.KeyValueDocumentStore
import io.github.valerioisufi.pageboard.store.OpenDocuments
import io.github.valerioisufi.pageboard.sync.StoreSharedDocuments
import io.github.valerioisufi.pageboard.sync.SyncEngine
import io.github.valerioisufi.pageboard.sync.protocol.DeviceIdentity
import io.github.valerioisufi.pageboard.sync.protocol.InMemoryNetwork
import io.github.valerioisufi.pageboard.sync.protocol.Replica
import io.github.valerioisufi.pageboard.sync.protocol.Role
import io.github.valerioisufi.pageboard.sync.protocol.SyncException
import io.github.valerioisufi.pageboard.sync.protocol.mlsGroupId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest

/**
 * End-to-end [SyncEngine] integration test backed by the real Rust OpenMLS 0.9.2 engine
 * ([NativeMlsGroupService]).
 */
class OpenMlsSyncTest {

    @Test
    fun syncEngineUsesRealOpenMlsWelcomeCommitsRemovalAndExpectedCommitter() = runTest(timeout = 2.minutes) {
        val failures = mutableListOf<Throwable>()
        val dispatcher = StandardTestDispatcher(testScheduler)
        val work = CoroutineScope(SupervisorJob() + dispatcher + CoroutineExceptionHandler { _, e -> failures += e })
        val network = InMemoryNetwork()

        val adaId = DeviceIdentity.generate()
        val bobId = DeviceIdentity.generate()
        val carlId = DeviceIdentity.generate()

        val adaMls = assertNotNull(NativeMlsGroupService.openOrNull(adaId, dbPath = null), "native OpenMLS bridge must load")
        val bobMls = NativeMlsGroupService(bobId, dbPath = null)
        val carlMls = NativeMlsGroupService(carlId, dbPath = null)

        try {
            fun makeStore(id: DeviceIdentity) = KeyValueDocumentStore(
                InMemoryKeyValueStorage().apply {
                    set("pageboard.index", """{"replicaId":"${Replica.of(id.publicKey)}","identitySlot":"${DeviceIdentity.DEFAULT_SLOT}"}""")
                },
                scope = work
            )

            val adaStore = makeStore(adaId)
            val bobStore = makeStore(bobId)
            val carlStore = makeStore(carlId)
            val adaDocs = OpenDocuments(adaStore, dispatcher, work)
            val bobDocs = OpenDocuments(bobStore, dispatcher, work)
            val carlDocs = OpenDocuments(carlStore, dispatcher, work)
            val adaShared = StoreSharedDocuments(adaStore, adaDocs)
            val bobShared = StoreSharedDocuments(bobStore, bobDocs)
            val carlShared = StoreSharedDocuments(carlStore, carlDocs)

            val ada = SyncEngine(adaDocs, adaShared, work, { "Ada" }, identity = adaId, keepAliveMs = 0, mls = adaMls)
            val bob = SyncEngine(bobDocs, bobShared, work, { "Bob" }, identity = bobId, keepAliveMs = 0, mls = bobMls)
            val carl = SyncEngine(carlDocs, carlShared, work, { "Carl" }, identity = carlId, keepAliveMs = 0, mls = carlMls)

            val adaTransport = network.transport("ada")
            val bobTransport = network.transport("bob")
            val carlTransport = network.transport("carl")
            work.launch { adaTransport.incoming.collect { ada.accept(it) } }
            work.launch { bobTransport.incoming.collect { bob.accept(it) } }
            work.launch { carlTransport.incoming.collect { carl.accept(it) } }

            // 1. Ada shares and admits Bob via real OpenMLS Welcome
            val doc = adaStore.createDocument("Notes")
            val bobInvite = assertNotNull(ada.invite(doc.id, "Notes", Role.EDITOR, addresses = mapOf("memory" to "ada")))
            bob.join(bobInvite)
            bob.connect(bobTransport.connect("ada"), bobInvite.documentId, bobInvite.key)
            advanceUntilIdle()

            val adaOpen = assertNotNull(adaDocs.open(doc.id))
            adaOpen.edit { it.submit(RenameDocument("Waves")) }
            adaDocs.close(adaOpen)
            advanceUntilIdle()

            val bobOpen = assertNotNull(bobDocs.open(doc.id))
            assertEquals("Waves", bobOpen.edit { it.document.title })
            bobDocs.close(bobOpen)

            val epoch2 = assertNotNull(adaShared.stateOf(doc.id)).epoch
            assertEquals(adaShared.stateOf(doc.id)?.key, bobShared.stateOf(doc.id)?.key)

            // 2. Carl joins -> OpenMLS Commit advances Ada and Bob to epoch 3
            val carlInvite = assertNotNull(ada.invite(doc.id, "Notes", Role.EDITOR, addresses = mapOf("memory" to "ada")))
            carl.join(carlInvite)
            carl.connect(carlTransport.connect("ada"), carlInvite.documentId, carlInvite.key)
            advanceUntilIdle()

            val epoch3 = assertNotNull(adaShared.stateOf(doc.id)).epoch
            assertTrue(epoch3 > epoch2)
            assertEquals(epoch3, assertNotNull(bobShared.stateOf(doc.id)).epoch)
            assertEquals(epoch3, assertNotNull(carlShared.stateOf(doc.id)).epoch)
            assertEquals(adaShared.stateOf(doc.id)?.key, carlShared.stateOf(doc.id)?.key)
            assertEquals(adaShared.stateOf(doc.id)?.key, bobShared.stateOf(doc.id)?.key)

            // 3. Ada removes Bob -> Carl receives real OpenMLS Commit, Bob loses access
            ada.removeMember(doc.id, bobId.publicKey)
            val adaOpen2 = assertNotNull(adaDocs.open(doc.id))
            adaOpen2.edit { it.submit(RenameDocument("Optics")) }
            adaDocs.close(adaOpen2)
            advanceUntilIdle()

            val epoch4 = assertNotNull(adaShared.stateOf(doc.id)).epoch
            assertTrue(epoch4 > epoch3)
            assertEquals(epoch4, assertNotNull(carlShared.stateOf(doc.id)).epoch)
            assertNotEquals(adaShared.stateOf(doc.id)?.key, bobShared.stateOf(doc.id)?.key)
            assertNull(bob.memberships.value[doc.id]?.memberOf(bobId.publicKey))

            val carlOpen = assertNotNull(carlDocs.open(doc.id))
            assertEquals("Optics", carlOpen.edit { it.document.snapshot().title })
            carlDocs.close(carlOpen)

            // 4. Expected committer enforcement on real OpenMLS node
            val gid = mlsGroupId(doc.id)
            val nonOwnerCommit = carlMls.updateExtension(gid, byteArrayOf(1, 2, 3))
            assertFailsWith<SyncException> {
                adaMls.processMessage(gid, nonOwnerCommit.commit, expectedCommitter = adaId.publicKey.encodeToByteArray())
            }

            assertEquals(emptyList(), failures)
        } finally {
            work.cancel()
            adaMls.close()
            bobMls.close()
            carlMls.close()
        }
    }
}
