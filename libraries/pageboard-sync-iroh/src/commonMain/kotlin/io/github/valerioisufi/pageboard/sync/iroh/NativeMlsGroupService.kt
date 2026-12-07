package io.github.valerioisufi.pageboard.sync.iroh

import io.github.valerioisufi.pageboard.sync.protocol.DeviceIdentity
import io.github.valerioisufi.pageboard.sync.protocol.ExperimentalSyncApi
import io.github.valerioisufi.pageboard.sync.protocol.MlsAddResult
import io.github.valerioisufi.pageboard.sync.protocol.MlsCommitResult
import io.github.valerioisufi.pageboard.sync.protocol.MlsGroupMember
import io.github.valerioisufi.pageboard.sync.protocol.MlsGroupService
import io.github.valerioisufi.pageboard.sync.protocol.MlsGroupSummary
import io.github.valerioisufi.pageboard.sync.protocol.MlsProcessed
import io.github.valerioisufi.pageboard.sync.protocol.SyncException
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized

/**
 * [MlsGroupService] backed by OpenMLS 0.9.2 (`sew-mls-crypto`) and WAL SQLite inside the unified
 * native bridge (`native/iroh-bridge`).
 *
 * Uses a dedicated MLS-only native node (`alpn = ""`) so MLS group state persists in [dbPath]
 * (or in-memory SQLite when [dbPath] is `null`) independently of transport start/stop lifecycles.
 */
@ExperimentalSyncApi
public class NativeMlsGroupService private constructor(
    private val bridge: SyncNativeBridge,
    private val node: Long
) : MlsGroupService {
    private val lock = SynchronizedObject()
    private var closed = false

    /** Creates an [NativeMlsGroupService] bound to [identity] and optional SQLite path [dbPath]. */
    public constructor(identity: DeviceIdentity, dbPath: String? = null) : this(
        bridge = syncNativeBridge ?: throw SyncException("Native iroh/MLS bridge is unavailable"),
        node = openNode(syncNativeBridge ?: throw SyncException("Native iroh/MLS bridge is unavailable"), identity, dbPath)
    )

    override fun createGroup(groupId: ByteArray, extension: ByteArray): MlsGroupSummary = exec(
        CommandCbor(t = "mls_create_group", groupId = groupId, extension = extension)
    ).toGroupSummary()

    override fun generateKeyPackage(): ByteArray = exec(
        CommandCbor(t = "mls_key_package")
    ).bytes ?: throw SyncException("Missing MLS key package bytes")

    override fun addMember(groupId: ByteArray, keyPackage: ByteArray, extension: ByteArray?): MlsAddResult {
        val reply = exec(
            CommandCbor(
                t = "mls_add_member",
                groupId = groupId,
                keyPackage = keyPackage,
                extension = extension
            )
        )
        return MlsAddResult(
            commit = reply.commit ?: throw SyncException("Missing MLS commit bytes"),
            welcome = reply.welcome ?: throw SyncException("Missing MLS welcome bytes"),
            summary = reply.toGroupSummary()
        )
    }

    override fun removeMember(groupId: ByteArray, memberIdentity: ByteArray, extension: ByteArray?): MlsCommitResult {
        val reply = exec(
            CommandCbor(
                t = "mls_remove_member",
                groupId = groupId,
                memberIdentity = memberIdentity,
                extension = extension
            )
        )
        return MlsCommitResult(
            commit = reply.commit ?: throw SyncException("Missing MLS commit bytes"),
            summary = reply.toGroupSummary()
        )
    }

    override fun updateExtension(groupId: ByteArray, extension: ByteArray): MlsCommitResult {
        val reply = exec(
            CommandCbor(
                t = "mls_update_extension",
                groupId = groupId,
                extension = extension
            )
        )
        return MlsCommitResult(
            commit = reply.commit ?: throw SyncException("Missing MLS commit bytes"),
            summary = reply.toGroupSummary()
        )
    }

    override fun joinFromWelcome(welcome: ByteArray): MlsGroupSummary = exec(
        CommandCbor(t = "mls_join_welcome", welcome = welcome)
    ).toGroupSummary()

    override fun encryptApplication(groupId: ByteArray, plaintext: ByteArray): ByteArray = exec(
        CommandCbor(t = "mls_encrypt", groupId = groupId, plaintext = plaintext)
    ).bytes ?: throw SyncException("Missing MLS ciphertext bytes")

    override fun processMessage(groupId: ByteArray, message: ByteArray, expectedCommitter: ByteArray?): MlsProcessed {
        val reply = exec(
            CommandCbor(
                t = "mls_process",
                groupId = groupId,
                message = message,
                expectedCommitter = expectedCommitter
            )
        )
        return when (reply.kind) {
            "application" -> MlsProcessed.Application(
                senderIdentity = reply.senderIdentity ?: ByteArray(0),
                senderKey = reply.senderKey ?: ByteArray(0),
                epoch = reply.epoch ?: 0L,
                plaintext = reply.bytes ?: ByteArray(0)
            )
            "commit" -> MlsProcessed.Commit(
                summary = reply.toGroupSummary(),
                selfRemoved = reply.selfRemoved ?: false
            )
            "ignored" -> MlsProcessed.IgnoredOwnMessage
            else -> throw SyncException("Unexpected MLS process result kind: ${reply.kind}")
        }
    }

    override fun exportSecret(groupId: ByteArray, label: String, context: ByteArray, length: Int): ByteArray = exec(
        CommandCbor(
            t = "mls_export_secret",
            groupId = groupId,
            label = label,
            context = context,
            len = length.toLong()
        )
    ).bytes ?: throw SyncException("Missing MLS exported secret bytes")

    override fun groupInfo(groupId: ByteArray): MlsGroupSummary? = synchronized(lock) {
        if (closed) throw SyncException("MLS service is closed")
        val reply = bridge.command(node, CommandCbor(t = "mls_group_info", groupId = groupId))
        if (!reply.ok) {
            if (reply.error == "unknown mls group") return@synchronized null
            throw SyncException(reply.error ?: "mls_group_info failed")
        }
        reply.toGroupSummary()
    }

    override fun deleteGroup(groupId: ByteArray) {
        synchronized(lock) {
            if (closed) return@synchronized
            val reply = bridge.command(node, CommandCbor(t = "mls_delete_group", groupId = groupId))
            if (!reply.ok) throw SyncException(reply.error ?: "mls_delete_group failed")
        }
    }

    override fun close() {
        synchronized(lock) {
            if (closed) return@synchronized
            closed = true
            bridge.nodeDestroy(node)
        }
    }

    private fun exec(command: CommandCbor): CommandReplyCbor = synchronized(lock) {
        if (closed) throw SyncException("MLS service is closed")
        val reply = bridge.command(node, command)
        if (!reply.ok) throw SyncException(reply.error ?: "${command.t} failed")
        reply
    }

    private fun CommandReplyCbor.toGroupSummary(): MlsGroupSummary = MlsGroupSummary(
        groupId = bytes ?: throw SyncException("Missing MLS group id"),
        epoch = epoch ?: 0L,
        extension = extension ?: ByteArray(0),
        members = members.orEmpty().map { MlsGroupMember(it.identity, it.signatureKey) },
        active = active ?: false
    )

    public companion object {
        /** Whether the native OpenMLS bridge is available on this platform. */
        public val isAvailable: Boolean get() = syncNativeBridge != null

        /** Opens a [NativeMlsGroupService] when the native bridge is available, or returns `null`. */
        public fun openOrNull(identity: DeviceIdentity, dbPath: String? = null): NativeMlsGroupService? {
            val bridge = syncNativeBridge ?: return null
            return NativeMlsGroupService(bridge, openNode(bridge, identity, dbPath))
        }

        private fun openNode(bridge: SyncNativeBridge, identity: DeviceIdentity, dbPath: String?): Long {
            val created = bridge.createNode(
                NodeConfigCbor(
                    secretKey = ByteArray(0),
                    relays = "",
                    token = "",
                    alpn = "",
                    mlsDbPath = dbPath,
                    credentialIdentity = identity.publicKey.encodeToByteArray()
                )
            )
            if (!created.ok || created.node == null) {
                throw SyncException(created.error ?: "Failed to initialize native MLS node")
            }
            return created.node
        }
    }
}
