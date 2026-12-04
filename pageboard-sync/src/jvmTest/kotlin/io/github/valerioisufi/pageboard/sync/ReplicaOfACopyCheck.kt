package io.github.valerioisufi.pageboard.sync

import androidx.room.Room
import io.github.valerioisufi.pageboard.ink.InkStrokeModeller
import io.github.valerioisufi.pageboard.store.room.RoomDocumentStore
import io.github.valerioisufi.pageboard.store.room.db.PageboardDatabase
import io.github.valerioisufi.pageboard.store.room.db.createPageboardDatabase
import io.github.valerioisufi.pageboard.sync.protocol.DeviceIdentity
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
                    for (documentId in documentIds) {
                        val memberships = documentMemberships[documentId].orEmpty()
                        for (op in store.operationsAfter(documentId, emptyMap())) {
                            val replica = op.id.replica
                            countsByReplica[replica] = (countsByReplica[replica] ?: 0) + 1
                            if (memberships.isNotEmpty()) {
                                check(replica in ownReplicas || memberships.any { it.knows(replica) }) {
                                    "Replica $replica in document $documentId is neither own nor in any membership"
                                }
                            }
                        }
                    }

                    for (space in spaces) {
                        val membership = space.sharing.takeIf { it.isNotBlank() }?.let(SharingState::decode)?.members
                        for (op in store.catalogOperationsAfter(space.id, emptyMap())) {
                            val replica = op.id.replica
                            countsByReplica[replica] = (countsByReplica[replica] ?: 0) + 1
                            if (membership != null) {
                                check(replica in ownReplicas || membership.knows(replica)) {
                                    "Replica $replica in space ${space.id} is neither own nor in space membership"
                                }
                            }
                        }
                    }

                    println("Bound derived replica $derived (slot ${store.identitySlot()}); ${former.size} former replica(s)")
                    println("Checked ${documentIds.size} documents and ${spaces.size} spaces")
                    for (r in former) {
                        println("  former replica $r: ${countsByReplica[r] ?: 0} operation(s)")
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
