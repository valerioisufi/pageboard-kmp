package io.github.valerioisufi.pageboard.sync

import androidx.room.Room
import io.github.valerioisufi.pageboard.ink.InkStrokeModeller
import io.github.valerioisufi.pageboard.store.room.RoomDocumentStore
import io.github.valerioisufi.pageboard.store.room.db.PageboardDatabase
import io.github.valerioisufi.pageboard.store.room.db.createPageboardDatabase
import io.github.valerioisufi.pageboard.model.change.OperationId
import io.github.valerioisufi.pageboard.sync.protocol.DeviceIdentity
import io.github.valerioisufi.pageboard.sync.protocol.Membership
import io.github.valerioisufi.pageboard.sync.protocol.Replica
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlinx.coroutines.runBlocking

/**
 * Verifies migrating and binding a copy of a database without touching the original file or any
 * live `SecureStore` identity (see `docs/plans/replica-from-device-key.md`, phase 3), never run
 * by `jvmTest`:
 *
 *     ./gradlew :pageboard-sync:jvmTest --tests '*ReplicaOfACopyCheck*' -Ppageboard.replicaCopy=<db-file>
 */
class ReplicaOfACopyCheck {
    @Test
    fun check() {
        val source = System.getProperty("pageboard.replicaCopy")?.takeIf { it.isNotBlank() }?.let(::File) ?: return
        check(source.isFile) { "Not a database file: $source" }
        val scratchDir = Files.createTempDirectory("pageboard-replica-copy").toFile()
        try {
            val copy = File(scratchDir, source.name)
            source.copyTo(copy, overwrite = true)
            for (suffix in listOf("-wal", "-shm")) {
                val sidecar = File("${source.path}$suffix")
                if (sidecar.isFile) sidecar.copyTo(File("${copy.path}$suffix"), overwrite = true)
            }
            val database = createPageboardDatabase(Room.databaseBuilder<PageboardDatabase>(name = copy.absolutePath))
            val store = RoomDocumentStore(database, InkStrokeModeller)
            try {
                runBlocking {
                    val scratchIdentity = DeviceIdentity.generate()
                    val identity = StoreIdentity.of(store) { scratchIdentity }
                    val derived = store.replicaId()
                    check(derived == Replica.of(identity.publicKey)) { "Store did not bind to derived replica" }
                    val former = store.formerReplicaIds()
                    val ownReplicas = former + derived

                    val documentMemberships = store.sharingSecrets().mapValues { (_, secret) ->
                        SharingState.decode(secret)?.let(DocumentAccess::decode)?.all
                            ?.mapNotNull { it.members }.orEmpty()
                    }
                    val spaces = store.spaces()
                    val documentIds = store.library().documents.mapTo(mutableSetOf()) { it.id } + documentMemberships.keys

                    val countsByReplica = mutableMapOf<String, Int>()
                    val unprovenHistorical = mutableMapOf<Pair<String, String>, Int>()

                    fun inspectOps(
                        scopeLabel: String,
                        ids: List<OperationId>,
                        memberships: List<Membership>,
                        proofs: Map<OperationId, ByteArray>
                    ) {
                        for (id in ids) {
                            val replica = id.replica
                            countsByReplica[replica] = (countsByReplica[replica] ?: 0) + 1
                            if (memberships.isNotEmpty() && replica !in ownReplicas && memberships.none { it.knows(replica) }) {
                                check(id !in proofs) {
                                    "Unknown replica $replica in $scopeLabel has a stored proof and would be relayed"
                                }
                                val key = replica to scopeLabel
                                unprovenHistorical[key] = (unprovenHistorical[key] ?: 0) + 1
                            }
                        }
                    }

                    for (documentId in documentIds) {
                        val memberships = documentMemberships[documentId].orEmpty()
                        val opIds = store.operationsAfter(documentId, emptyMap()).map { it.id }
                        val proofs = if (memberships.isEmpty()) emptyMap() else {
                            store.proofs(documentId, opIds.filter { it.replica !in ownReplicas })
                        }
                        inspectOps("document $documentId", opIds, memberships, proofs)
                    }

                    for (space in spaces) {
                        val memberships = listOfNotNull(space.sharing.takeIf { it.isNotBlank() }?.let(SharingState::decode)?.members)
                        val opIds = store.catalogOperationsAfter(space.id, emptyMap()).map { it.id }
                        val proofs = if (memberships.isEmpty()) emptyMap() else {
                            store.catalogProofs(space.id, opIds.filter { it.replica !in ownReplicas })
                        }
                        inspectOps("space ${space.id}", opIds, memberships, proofs)
                    }

                    println("Bound derived replica $derived (slot ${store.identitySlot()}); ${former.size} former replica(s)")
                    println("Checked ${documentIds.size} documents and ${spaces.size} spaces")
                    for (r in former) {
                        println("  former replica $r: ${countsByReplica[r] ?: 0} operation(s)")
                    }
                    if (unprovenHistorical.isEmpty()) {
                        println("  no unproven unknown replicas")
                    } else {
                        for ((key, count) in unprovenHistorical) {
                            println("  unproven legacy replica ${key.first} in ${key.second}: $count operation(s), 0 proofs (not relayed)")
                        }
                    }
                }
            } finally {
                database.close()
            }
        } finally {
            scratchDir.deleteRecursively()
        }
    }
}
