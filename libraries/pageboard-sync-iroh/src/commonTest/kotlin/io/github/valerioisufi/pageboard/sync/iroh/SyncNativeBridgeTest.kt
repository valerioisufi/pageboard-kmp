package io.github.valerioisufi.pageboard.sync.iroh

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class SyncNativeBridgeTest {
    private fun key(seed: Int): ByteArray = ByteArray(32) { i -> (seed + i).toByte() }

    private fun nextNonTimeoutEvent(bridge: SyncNativeBridge, node: Long): NodeEventCbor {
        repeat(20) {
            bridge.nextEvent(node, 1_000)?.let { return it }
        }
        error("timed out waiting for event on node $node")
    }

    @Test
    fun lanModeConnectAndFramesAcrossFfi() = runTest {
        val bridge = syncNativeBridge ?: return@runTest
        val aliceCreate = bridge.createNode(
            NodeConfigCbor(
                secretKey = key(10),
                relays = "",
                token = "",
                alpn = "pageboard/sync/v2",
                credentialIdentity = "alice".encodeToByteArray()
            )
        )
        assertTrue(aliceCreate.ok, aliceCreate.error)
        val aliceNode = assertNotNull(aliceCreate.node)

        val bobCreate = bridge.createNode(
            NodeConfigCbor(
                secretKey = key(20),
                relays = "",
                token = "",
                alpn = "pageboard/sync/v2",
                credentialIdentity = "bob".encodeToByteArray()
            )
        )
        assertTrue(bobCreate.ok, bobCreate.error)
        val bobNode = assertNotNull(bobCreate.node)
        val bobId = assertNotNull(bobCreate.endpointId)

        try {
            val bobAddr = assertNotNull(bridge.command(bobNode, CommandCbor(t = "get_address", timeoutMs = 1_000)).text)
            assertTrue(bridge.command(aliceNode, CommandCbor(t = "add_local_peer", address = bobAddr)).ok)

            val dial = bridge.command(aliceNode, CommandCbor(t = "dial", address = bobId, timeoutMs = 10_000))
            assertTrue(dial.ok, dial.error)
            val connAlice = assertNotNull(dial.id)

            val evConn = nextNonTimeoutEvent(bridge, bobNode)
            assertEquals("incoming_connection", evConn.t)

            val openStream = bridge.command(aliceNode, CommandCbor(t = "open_stream", connId = connAlice))
            assertTrue(openStream.ok, openStream.error)
            val streamAlice = assertNotNull(openStream.id)

            val payload = "hello-over-5func-ffi".encodeToByteArray()
            assertTrue(bridge.command(aliceNode, CommandCbor(t = "send_frame", streamId = streamAlice, frame = payload, timeoutMs = 5_000)).ok)

            val evStream = nextNonTimeoutEvent(bridge, bobNode)
            assertEquals("incoming_stream", evStream.t)
            val evFrame = nextNonTimeoutEvent(bridge, bobNode)
            assertEquals("frame", evFrame.t)
            assertContentEquals(payload, evFrame.bytes)

            val pollDeferred = async(Dispatchers.IO) {
                withContext(Dispatchers.IO) { bridge.nextEvent(aliceNode, 30_000) }
            }
            bridge.nodeDestroy(aliceNode)
            val closedEv = pollDeferred.await()
            assertEquals("node_closed", closedEv?.t)
        } finally {
            bridge.nodeDestroy(aliceNode)
            bridge.nodeDestroy(bobNode)
        }
    }

    @Test
    fun twoPartyMlsLifecycleAcrossFfi() {
        val bridge = syncNativeBridge ?: return
        val alice = assertNotNull(
            bridge.createNode(
                NodeConfigCbor(
                    secretKey = key(31),
                    relays = "",
                    token = "",
                    alpn = "pageboard/sync/v2",
                    credentialIdentity = "alice-mls".encodeToByteArray()
                )
            ).node
        )
        val bob = assertNotNull(
            bridge.createNode(
                NodeConfigCbor(
                    secretKey = key(41),
                    relays = "",
                    token = "",
                    alpn = "pageboard/sync/v2",
                    credentialIdentity = "bob-mls".encodeToByteArray()
                )
            ).node
        )
        val groupId = "group-ffi-1".encodeToByteArray()
        try {
            val created = bridge.command(alice, CommandCbor(t = "mls_create_group", groupId = groupId, extension = "ext0".encodeToByteArray()))
            assertTrue(created.ok, created.error)
            assertEquals(0L, created.epoch)

            val bobKp = assertNotNull(bridge.command(bob, CommandCbor(t = "mls_key_package")).bytes)
            val added = bridge.command(
                alice,
                CommandCbor(t = "mls_add_member", groupId = groupId, keyPackage = bobKp, extension = "ext1".encodeToByteArray())
            )
            assertTrue(added.ok, added.error)
            assertEquals(1L, added.epoch)
            val welcome = assertNotNull(added.welcome)

            val joined = bridge.command(bob, CommandCbor(t = "mls_join_welcome", welcome = welcome))
            assertTrue(joined.ok, joined.error)
            assertEquals(1L, joined.epoch)
            assertContentEquals("ext1".encodeToByteArray(), joined.extension)

            val aliceSecret = assertNotNull(
                bridge.command(alice, CommandCbor(t = "mls_export_secret", groupId = groupId, label = "pb-mailbox", len = 32)).bytes
            )
            val bobSecret = assertNotNull(
                bridge.command(bob, CommandCbor(t = "mls_export_secret", groupId = groupId, label = "pb-mailbox", len = 32)).bytes
            )
            assertContentEquals(aliceSecret, bobSecret)

            val encrypted = assertNotNull(
                bridge.command(alice, CommandCbor(t = "mls_encrypt", groupId = groupId, plaintext = "mls-secret-note".encodeToByteArray())).bytes
            )
            val decrypted = bridge.command(bob, CommandCbor(t = "mls_process", groupId = groupId, message = encrypted))
            assertTrue(decrypted.ok, decrypted.error)
            assertEquals("application", decrypted.kind)
            assertContentEquals("alice-mls".encodeToByteArray(), decrypted.senderIdentity)
            assertContentEquals("mls-secret-note".encodeToByteArray(), decrypted.bytes)

            val removed = bridge.command(
                alice,
                CommandCbor(t = "mls_remove_member", groupId = groupId, memberIdentity = "bob-mls".encodeToByteArray(), extension = "ext2".encodeToByteArray())
            )
            assertTrue(removed.ok, removed.error)
            assertEquals(2L, removed.epoch)

            val aliceSecret2 = assertNotNull(
                bridge.command(alice, CommandCbor(t = "mls_export_secret", groupId = groupId, label = "pb-mailbox", len = 32)).bytes
            )
            assertFalse(aliceSecret.contentEquals(aliceSecret2))
        } finally {
            bridge.nodeDestroy(alice)
            bridge.nodeDestroy(bob)
        }
    }
}
