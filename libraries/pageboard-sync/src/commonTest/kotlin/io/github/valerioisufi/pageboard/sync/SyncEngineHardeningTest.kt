package io.github.valerioisufi.pageboard.sync

import io.github.valerioisufi.pageboard.model.AttachmentChange
import io.github.valerioisufi.pageboard.model.AttachmentReceiver
import io.github.valerioisufi.pageboard.model.AttachmentSource
import io.github.valerioisufi.pageboard.model.DocumentAttachments
import io.github.valerioisufi.pageboard.model.Stamp
import io.github.valerioisufi.pageboard.model.change.Operation
import io.github.valerioisufi.pageboard.model.change.OperationId
import io.github.valerioisufi.pageboard.model.change.RenameDocument
import io.github.valerioisufi.pageboard.platform.currentTimeMillis
import io.github.valerioisufi.pageboard.store.InMemoryKeyValueStorage
import io.github.valerioisufi.pageboard.store.KeyValueDocumentStore
import io.github.valerioisufi.pageboard.store.OpenDocuments
import io.github.valerioisufi.pageboard.sync.protocol.DeviceIdentity
import io.github.valerioisufi.pageboard.sync.protocol.InMemoryChannel
import io.github.valerioisufi.pageboard.sync.protocol.InMemoryMlsGroupService
import io.github.valerioisufi.pageboard.sync.protocol.InMemoryNetwork
import io.github.valerioisufi.pageboard.sync.protocol.OperationProof
import io.github.valerioisufi.pageboard.sync.protocol.OperationSeal
import io.github.valerioisufi.pageboard.sync.protocol.Replica
import io.github.valerioisufi.pageboard.sync.protocol.Role
import io.github.valerioisufi.pageboard.sync.protocol.SyncException
import io.github.valerioisufi.pageboard.sync.protocol.WireHello
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

class SyncEngineHardeningTest {

    private class SimpleAttachments : DocumentAttachments {
        val items = mutableMapOf<Pair<String, String>, ByteArray>()
        override val changes = MutableSharedFlow<AttachmentChange>(extraBufferCapacity = 16)

        fun put(documentId: String, key: String, bytes: ByteArray) {
            items[documentId to key] = bytes
            changes.tryEmit(AttachmentChange(documentId, key, "v-${bytes.size}"))
        }

        override suspend fun versions(documentId: String): Map<String, String> =
            items.filterKeys { it.first == documentId }.map { (k, v) -> k.second to "v-${v.size}" }.toMap()

        override suspend fun version(documentId: String, key: String): String? =
            items[documentId to key]?.let { "v-${it.size}" }

        override suspend fun wants(documentId: String, key: String, version: String): Boolean =
            (documentId to key) !in items

        override suspend fun open(documentId: String, key: String): AttachmentSource? {
            val bytes = items[documentId to key] ?: return null
            return object : AttachmentSource {
                override val version: String = "v-${bytes.size}"
                override val size: Long = bytes.size.toLong()
                override suspend fun read(offset: Long, length: Int): ByteArray =
                    bytes.copyOfRange(offset.toInt(), minOf(bytes.size, offset.toInt() + length))
            }
        }

        override suspend fun received(documentId: String, key: String, version: String): Long = 0L

        override suspend fun receive(
            documentId: String,
            key: String,
            version: String,
            size: Long,
            from: Long
        ): AttachmentReceiver = object : AttachmentReceiver {
            val chunks = mutableListOf<ByteArray>()
            override suspend fun write(bytes: ByteArray) {
                chunks.add(bytes)
            }

            override suspend fun complete() {
                val all = chunks.fold(ByteArray(0)) { acc, part -> acc + part }
                put(documentId, key, all)
            }

            override suspend fun cancel() {}
        }
    }

    private class StubConnection(
        override val documentId: String,
        override val space: Boolean,
        override val via: String?,
        override val opened: Boolean,
        override val authorized: Boolean,
        override val closed: Boolean,
        override val receivedAt: Long,
        override val peerDevice: String?
    ) : ManagedConnection

    @Test
    fun readerAttachmentRestartDoesNotResignOrDisconnect() = runTest(timeout = 2.minutes) {
        val failures = mutableListOf<Throwable>()
        val work = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler) + CoroutineExceptionHandler { _, e -> failures += e })
        try {
            val network = InMemoryNetwork()
            val adaId = DeviceIdentity.generate()
            val bobId = DeviceIdentity.generate()
            val adaStore = KeyValueDocumentStore(InMemoryKeyValueStorage().apply {
                set("pageboard.index", """{"replicaId":"${Replica.of(adaId.publicKey)}","identitySlot":"${DeviceIdentity.DEFAULT_SLOT}"}""")
            }, scope = work)
            val bobStore = KeyValueDocumentStore(InMemoryKeyValueStorage().apply {
                set("pageboard.index", """{"replicaId":"${Replica.of(bobId.publicKey)}","identitySlot":"${DeviceIdentity.DEFAULT_SLOT}"}""")
            }, scope = work)
            val adaDocs = OpenDocuments(adaStore, StandardTestDispatcher(testScheduler), work)
            val bobDocs = OpenDocuments(bobStore, StandardTestDispatcher(testScheduler), work)
            val adaAtt = SimpleAttachments()
            val bobAtt = SimpleAttachments()
            val adaMls = InMemoryMlsGroupService(adaId)
            val bobMls = InMemoryMlsGroupService(bobId)
            var adaRejected = 0
            val diagnostics = object : SyncDiagnostics {
                override fun onFrameRejected(documentId: String, reason: String) {
                    adaRejected++
                }
            }
            val ada = SyncEngine(adaDocs, StoreSharedDocuments(adaStore, adaDocs), work, { "Ada" }, attachments = adaAtt, identity = adaId, keepAliveMs = 0, mls = adaMls, diagnostics = diagnostics)
            var bob = SyncEngine(bobDocs, StoreSharedDocuments(bobStore, bobDocs), work, { "Bob" }, attachments = bobAtt, identity = bobId, keepAliveMs = 0, mls = bobMls)
            val adaTransport = network.transport("ada")
            val bobTransport = network.transport("bob")
            work.launch { adaTransport.incoming.collect { ada.accept(it) } }

            val doc = adaStore.createDocument("Notes")
            adaAtt.put(doc.id, "blob/notes.txt", "lecture".encodeToByteArray())
            val invite = assertNotNull(ada.invite(doc.id, "Notes", Role.READER, addresses = mapOf("memory" to "ada")))
            bob.join(invite)
            bob.connect(bobTransport.connect("ada"), invite.documentId, invite.key)
            advanceUntilIdle()
            assertTrue((doc.id to "blob/notes.txt") in bobAtt.items, "reader received attachment")

            // Simulate process restart on reader: fresh SyncEngine + empty ItemSignatures cache, same store & MLS
            bob.stop()
            advanceUntilIdle()
            assertNull(ItemSignatures({ bobId }, 4096).signed(bobAtt, doc.id, "blob/notes.txt", canSignNew = false))

            bob = SyncEngine(bobDocs, StoreSharedDocuments(bobStore, bobDocs), work, { "Bob" }, attachments = bobAtt, identity = bobId, keepAliveMs = 0, mls = bobMls)
            val key = bob.connectionKeys().first { it.first == doc.id }.second
            bob.connect(bobTransport.connect("ada"), doc.id, key)
            advanceUntilIdle()

            assertTrue(ada.peers.value.any { it.device == bobId.publicKey }, "reader stays connected cleanly")
            assertTrue(bob.peers.value.any { it.device == adaId.publicKey })
            assertEquals(0, adaRejected)
            assertEquals(emptyList(), failures)
        } finally {
            work.cancel()
        }
    }

    @Test
    fun pendingOperationsBoundRejectsBeforePersistingProofs() = runTest(timeout = 2.minutes) {
        val work = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        try {
            val network = InMemoryNetwork()
            val adaId = DeviceIdentity.generate()
            val bobId = DeviceIdentity.generate()
            val adaStore = KeyValueDocumentStore(InMemoryKeyValueStorage().apply {
                set("pageboard.index", """{"replicaId":"${Replica.of(adaId.publicKey)}","identitySlot":"${DeviceIdentity.DEFAULT_SLOT}"}""")
            }, scope = work)
            val adaDocs = OpenDocuments(adaStore, StandardTestDispatcher(testScheduler), work)
            val bobStore = KeyValueDocumentStore(InMemoryKeyValueStorage().apply {
                set("pageboard.index", """{"replicaId":"${Replica.of(bobId.publicKey)}","identitySlot":"${DeviceIdentity.DEFAULT_SLOT}"}""")
            }, scope = work)
            val bobDocs = OpenDocuments(bobStore, StandardTestDispatcher(testScheduler), work)
            val ada = SyncEngine(adaDocs, StoreSharedDocuments(adaStore, adaDocs), work, { "Ada" }, identity = adaId, keepAliveMs = 0)
            val bob = SyncEngine(bobDocs, StoreSharedDocuments(bobStore, bobDocs), work, { "Bob" }, identity = bobId, keepAliveMs = 0)
            val adaTransport = network.transport("ada")
            val bobTransport = network.transport("bob")
            work.launch { adaTransport.incoming.collect { ada.accept(it) } }
            work.launch { bobTransport.incoming.collect { bob.accept(it) } }

            val doc = adaStore.createDocument("Notes")
            val invite = assertNotNull(ada.invite(doc.id, "Notes", Role.EDITOR, addresses = mapOf("memory" to "ada")))
            bob.join(invite)
            bob.connect(bobTransport.connect("ada"), invite.documentId, invite.key)
            advanceUntilIdle()
            val key = bob.connectionKeys().first { it.first == doc.id }.second
            bob.stop()
            advanceUntilIdle()

            // Impostor connection as Bob sends > 20,000 out-of-order ops (skipping sequence 1)
            val (channel, theirs) = InMemoryChannel.pair()
            ada.accept(theirs)
            channel.send(WireHello(tag = key.tag).encode())
            runCurrent()
            assertNotNull(WireHello.decode(assertNotNull(channel.receive())))
            val challenge = assertNotNull(SyncCodec.decode(assertNotNull(channel.receive())) as? Challenge)
            val membership = assertNotNull(bob.memberships.value[doc.id])
            val proof = bobId.sign(helloProof(challenge.nonce, key.tag, bobId.publicKey))
            channel.send(SyncCodec.encode(Hello("Bob", emptyMap(), true, bobId.publicKey, proof, membership.version, membership.epoch)))
            runCurrent()

            val bobReplica = Replica.of(bobId.publicKey)
            val seal = OperationSeal(key)
            val baseTime = currentTimeMillis()
            // Send sequences 2..20001 in batches of 200 (fits within MAX_PENDING = 20_000)
            var seq = 2L
            repeat(100) {
                val ops = (0 until 200).map {
                    val s = seq++
                    val op = Operation(OperationId(bobReplica, s), Stamp(baseTime + s, 0, bobReplica), RenameDocument("Op $s"))
                    seal.seal(bobReplica, s, OperationProof.sign(bobId, doc.id, bobReplica, s, SyncCodec.encodeOperation(op)))
                }
                channel.send(SyncCodec.encode(Operations(ops)))
            }
            advanceUntilIdle()

            // Next batch (20002..20201) exceeds MAX_PENDING and must fail before persisting proofs
            val overflow = (0 until 200).map {
                val s = seq++
                val op = Operation(OperationId(bobReplica, s), Stamp(baseTime + s, 0, bobReplica), RenameDocument("Op $s"))
                seal.seal(bobReplica, s, OperationProof.sign(bobId, doc.id, bobReplica, s, SyncCodec.encodeOperation(op)))
            }
            channel.send(SyncCodec.encode(Operations(overflow)))
            advanceUntilIdle()

            // Over-limit proof was NOT persisted
            assertTrue(adaStore.proofs(doc.id, listOf(OperationId(bobReplica, 20_002L))).isEmpty())
            assertFailsWith<SyncException> {
                while (true) channel.send(SyncCodec.encode(Ping))
            }
        } finally {
            work.cancel()
        }
    }

    @Test
    fun crossAccessTwinConnectionsDoNotCollide() = runTest {
        val manager = ConnectionManager<StubConnection>()
        val ownLink = StubConnection(
            documentId = "doc-1",
            space = false,
            via = null,
            opened = true,
            authorized = true,
            closed = false,
            receivedAt = 100L,
            peerDevice = "bob"
        )
        val spaceViaLink = StubConnection(
            documentId = "doc-1",
            space = false,
            via = "space-1",
            opened = false,
            authorized = true,
            closed = false,
            receivedAt = 200L,
            peerDevice = "bob"
        )
        val duplicateOwnLink = StubConnection(
            documentId = "doc-1",
            space = false,
            via = null,
            opened = false,
            authorized = true,
            closed = false,
            receivedAt = 300L,
            peerDevice = "bob"
        )
        manager.add(ownLink)
        assertNull(manager.findTwin(spaceViaLink, "bob"), "via=space-1 must not collide with via=null")
        assertSame(ownLink, manager.findTwin(duplicateOwnLink, "bob"), "identical access tuple finds twin")
    }
}
