package io.github.valerioisufi.pageboard.sync.iroh

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.cbor.ByteString
import kotlinx.serialization.cbor.Cbor
import kotlinx.serialization.decodeFromByteArray
import kotlinx.serialization.encodeToByteArray

@OptIn(ExperimentalSerializationApi::class)
internal val syncFfiCbor: Cbor = Cbor {
    ignoreUnknownKeys = true
    encodeDefaults = false
}

@OptIn(ExperimentalSerializationApi::class)
@Serializable
internal class NodeConfigCbor(
    @ByteString
    @SerialName("secret_key")
    val secretKey: ByteArray,
    val relays: String,
    val token: String,
    val alpn: String,
    @SerialName("mls_db_path")
    val mlsDbPath: String? = null,
    @ByteString
    @SerialName("credential_identity")
    val credentialIdentity: ByteArray,
    @SerialName("initial_max_frame")
    val initialMaxFrame: Long? = null,
    @SerialName("blob_dir")
    val blobDir: String? = null
)

@Serializable
internal class NodeCreateReplyCbor(
    val ok: Boolean,
    val node: Long? = null,
    @SerialName("endpoint_id")
    val endpointId: String? = null,
    val error: String? = null
)

@OptIn(ExperimentalSerializationApi::class)
@Serializable
internal class MlsMemberCbor(
    @ByteString
    val identity: ByteArray,
    @ByteString
    @SerialName("signature_key")
    val signatureKey: ByteArray
)

@OptIn(ExperimentalSerializationApi::class)
@Serializable
internal class CommandCbor(
    val t: String,
    @SerialName("timeout_ms")
    val timeoutMs: Long? = null,
    val address: String? = null,
    @SerialName("peer_id")
    val peerId: String? = null,
    val alpn: String? = null,
    @SerialName("conn_id")
    val connId: Long? = null,
    @SerialName("stream_id")
    val streamId: Long? = null,
    @ByteString
    val frame: ByteArray? = null,
    @SerialName("max_size")
    val maxSize: Long? = null,
    @ByteString
    @SerialName("group_id")
    val groupId: ByteArray? = null,
    @ByteString
    val extension: ByteArray? = null,
    @ByteString
    @SerialName("key_package")
    val keyPackage: ByteArray? = null,
    @ByteString
    @SerialName("member_identity")
    val memberIdentity: ByteArray? = null,
    @ByteString
    val welcome: ByteArray? = null,
    @ByteString
    val plaintext: ByteArray? = null,
    @ByteString
    val message: ByteArray? = null,
    @ByteString
    @SerialName("expected_committer")
    val expectedCommitter: ByteArray? = null,
    val label: String? = null,
    @ByteString
    val context: ByteArray? = null,
    val len: Long? = null
)

@OptIn(ExperimentalSerializationApi::class)
@Serializable
internal class CommandReplyCbor(
    val ok: Boolean,
    val error: String? = null,
    val text: String? = null,
    val id: Long? = null,
    @ByteString
    val bytes: ByteArray? = null,
    @ByteString
    val commit: ByteArray? = null,
    @ByteString
    val welcome: ByteArray? = null,
    val epoch: Long? = null,
    @ByteString
    val extension: ByteArray? = null,
    val members: List<MlsMemberCbor>? = null,
    val active: Boolean? = null,
    val kind: String? = null,
    @ByteString
    @SerialName("sender_identity")
    val senderIdentity: ByteArray? = null,
    @ByteString
    @SerialName("sender_key")
    val senderKey: ByteArray? = null,
    @SerialName("self_removed")
    val selfRemoved: Boolean? = null,
    @SerialName("relay_sent")
    val relaySent: Long? = null,
    @SerialName("relay_received")
    val relayReceived: Long? = null,
    @SerialName("direct_sent")
    val directSent: Long? = null,
    @SerialName("direct_received")
    val directReceived: Long? = null,
    @SerialName("rtt_ms")
    val rttMs: Long? = null,
    @SerialName("path_kind")
    val pathKind: Int? = null
)

@OptIn(ExperimentalSerializationApi::class)
@Serializable
internal class NodeEventCbor(
    val t: String,
    @SerialName("conn_id")
    val connId: Long? = null,
    @SerialName("stream_id")
    val streamId: Long? = null,
    @SerialName("remote_id")
    val remoteId: String? = null,
    @ByteString
    val bytes: ByteArray? = null,
    val reason: String? = null
)

@OptIn(ExperimentalSerializationApi::class)
internal fun SyncNativeBridge.createNode(config: NodeConfigCbor): NodeCreateReplyCbor =
    syncFfiCbor.decodeFromByteArray(nodeCreate(syncFfiCbor.encodeToByteArray(config)))

@OptIn(ExperimentalSerializationApi::class)
internal fun SyncNativeBridge.command(node: Long, command: CommandCbor): CommandReplyCbor =
    syncFfiCbor.decodeFromByteArray(sendCommand(node, syncFfiCbor.encodeToByteArray(command)))

@OptIn(ExperimentalSerializationApi::class)
internal fun SyncNativeBridge.nextEvent(node: Long, timeoutMs: Long): NodeEventCbor? =
    pollEvent(node, timeoutMs)?.let { syncFfiCbor.decodeFromByteArray<NodeEventCbor>(it) }
