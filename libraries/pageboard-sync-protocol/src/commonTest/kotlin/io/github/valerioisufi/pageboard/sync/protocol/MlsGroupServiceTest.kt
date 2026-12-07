package io.github.valerioisufi.pageboard.sync.protocol

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalSyncApi::class)
class MlsGroupServiceTest {

    @Test
    fun threePartyLifecycleExtensionAndForwardSecrecy() {
        val adaId = DeviceIdentity.generate()
        val bobId = DeviceIdentity.generate()
        val carolId = DeviceIdentity.generate()

        val adaMls = InMemoryMlsGroupService(adaId)
        val bobMls = InMemoryMlsGroupService(bobId)
        val carolMls = InMemoryMlsGroupService(carolId)

        val gid = mlsGroupId("doc-1")
        val ext0 = MlsGroupExtension(membership = Membership("doc-1", adaId.publicKey, version = 1, epoch = 1)).encode()
        val summary0 = adaMls.createGroup(gid, ext0)
        assertEquals(0L, summary0.epoch)
        assertEquals(1, summary0.members.size)

        // Bob joins at epoch 1
        val ext1 = MlsGroupExtension(membership = Membership("doc-1", adaId.publicKey, version = 2, epoch = 2)).encode()
        val addBob = adaMls.addMember(gid, bobMls.generateKeyPackage(), ext1)
        assertEquals(1L, addBob.summary.epoch)
        val bobJoined = bobMls.joinFromWelcome(addBob.welcome)
        assertEquals(1L, bobJoined.epoch)
        assertEquals(ext1.toList(), bobJoined.extension.toList())

        // Carol joins at epoch 2; Bob advances via Commit
        val ext2 = MlsGroupExtension(membership = Membership("doc-1", adaId.publicKey, version = 3, epoch = 3)).encode()
        val addCarol = adaMls.addMember(gid, carolMls.generateKeyPackage(), ext2)
        carolMls.joinFromWelcome(addCarol.welcome)
        val bobAdvance = bobMls.processMessage(gid, addCarol.commit, expectedCommitter = adaId.publicKey.encodeToByteArray())
        assertTrue(bobAdvance is MlsProcessed.Commit && !bobAdvance.selfRemoved)

        // All three derive matching epoch keys & mailbox keys in epoch 2
        assertEquals(adaMls.exportEpochKey(gid), bobMls.exportEpochKey(gid))
        assertEquals(adaMls.exportEpochKey(gid), carolMls.exportEpochKey(gid))
        assertEquals(adaMls.exportMailboxKey(gid).id, carolMls.exportMailboxKey(gid).id)

        // Application cipher round-trip
        val cipher = adaMls.encryptApplication(gid, "hello".encodeToByteArray())
        val app = carolMls.processMessage(gid, cipher) as MlsProcessed.Application
        assertEquals("hello", app.plaintext.decodeToString())

        // Remove Bob -> epoch 3 rotates keys; Bob cannot decrypt epoch 3 or export secrets
        val ext3 = MlsGroupExtension(membership = Membership("doc-1", adaId.publicKey, version = 4, epoch = 4)).encode()
        val removeBob = adaMls.removeMember(gid, bobId.publicKey.encodeToByteArray(), ext3)
        val carolRemove = carolMls.processMessage(gid, removeBob.commit, expectedCommitter = adaId.publicKey.encodeToByteArray()) as MlsProcessed.Commit
        assertFalse(carolRemove.selfRemoved)
        val bobRemove = bobMls.processMessage(gid, removeBob.commit, expectedCommitter = adaId.publicKey.encodeToByteArray()) as MlsProcessed.Commit
        assertTrue(bobRemove.selfRemoved)
        assertFailsWith<SyncException> { bobMls.exportEpochKey(gid) }

        assertEquals(adaMls.exportEpochKey(gid), carolMls.exportEpochKey(gid))
        assertNotEquals(adaMls.exportMailboxKey(gid).id, MailboxKey.fromSecret(ByteArray(32) { 9 }).id)

        val secretMsg = adaMls.encryptApplication(gid, "post-removal".encodeToByteArray())
        assertFailsWith<SyncException> { bobMls.processMessage(gid, secretMsg) }
        val decrypted = carolMls.processMessage(gid, secretMsg) as MlsProcessed.Application
        assertEquals("post-removal", decrypted.plaintext.decodeToString())
    }

    @Test
    fun nonOwnerCommitIsRejectedWithoutMutatingVictimState() {
        val adaId = DeviceIdentity.generate()
        val bobId = DeviceIdentity.generate()
        val carolId = DeviceIdentity.generate()

        val adaMls = InMemoryMlsGroupService(adaId)
        val bobMls = InMemoryMlsGroupService(bobId)
        val carolMls = InMemoryMlsGroupService(carolId)

        val gid = mlsGroupId("doc-owner-only")
        val ext0 = MlsGroupExtension(membership = Membership("doc-owner-only", adaId.publicKey, version = 1, epoch = 1)).encode()
        adaMls.createGroup(gid, ext0)

        val ext1 = MlsGroupExtension(membership = Membership("doc-owner-only", adaId.publicKey, version = 2, epoch = 2)).encode()
        val addBob = adaMls.addMember(gid, bobMls.generateKeyPackage(), ext1)
        bobMls.joinFromWelcome(addBob.welcome)

        val ext2 = MlsGroupExtension(membership = Membership("doc-owner-only", adaId.publicKey, version = 3, epoch = 3)).encode()
        val addCarol = adaMls.addMember(gid, carolMls.generateKeyPackage(), ext2)
        carolMls.joinFromWelcome(addCarol.welcome)
        bobMls.processMessage(gid, addCarol.commit, expectedCommitter = adaId.publicKey.encodeToByteArray())

        // Non-owner rogue commit must be rejected without mutating Carol's epoch/extension
        val rogueExt = MlsGroupExtension(membership = Membership("doc-owner-only", adaId.publicKey, version = 99, epoch = 99)).encode()
        val rogueCommit = bobMls.updateExtension(gid, rogueExt).commit
        assertFailsWith<SyncException> {
            carolMls.processMessage(gid, rogueCommit, expectedCommitter = adaId.publicKey.encodeToByteArray())
        }
        val carolInfo = carolMls.groupInfo(gid)!!
        assertEquals(2L, carolInfo.epoch)
        assertContentEquals(ext2, carolInfo.extension)
    }
}
