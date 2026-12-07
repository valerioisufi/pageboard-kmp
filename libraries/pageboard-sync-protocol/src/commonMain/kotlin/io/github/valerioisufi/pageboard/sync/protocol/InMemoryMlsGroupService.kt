package io.github.valerioisufi.pageboard.sync.protocol

import dev.whyoleg.cryptography.CryptographyProvider
import dev.whyoleg.cryptography.algorithms.AES
import dev.whyoleg.cryptography.algorithms.EC
import dev.whyoleg.cryptography.algorithms.ECDH
import dev.whyoleg.cryptography.algorithms.HMAC
import dev.whyoleg.cryptography.algorithms.SHA256
import dev.whyoleg.cryptography.random.CryptographyRandom
import io.github.valerioisufi.pageboard.platform.Sha256
import io.github.valerioisufi.pageboard.platform.SyncLock
import io.github.valerioisufi.pageboard.platform.syncLock
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.cbor.ByteString
import kotlinx.serialization.cbor.Cbor

/**
 * Pure-Kotlin [MlsGroupService] using P-256 ECDH, AES-256-GCM, HMAC-SHA256, and Ed25519
 * device signatures for tests and environments without the native OpenMLS library.
 */
@ExperimentalSyncApi
@OptIn(ExperimentalSerializationApi::class)
public class InMemoryMlsGroupService(private val identity: DeviceIdentity) : MlsGroupService {
    private val lock = SyncLock()
    private val ownIdentityBytes: ByteArray = identity.publicKey.encodeToByteArray()
    private val groups = mutableMapOf<String, GroupState>()
    private val pendingKeyPackages = mutableMapOf<String, ECDH.PrivateKey>()
    private var closed = false

    private val ecdh get() = CryptographyProvider.Default.get(ECDH)
    private val hmac get() = CryptographyProvider.Default.get(HMAC)
    private val aesGcm get() = CryptographyProvider.Default.get(AES.GCM)

    private class MemberSlot(
        val identity: ByteArray,
        val signatureKey: ByteArray,
        val hpkePub: ByteArray
    ) {
        fun toWire() = WireMember(identity, signatureKey, hpkePub)
        fun toGroupMember() = MlsGroupMember(identity.copyOf(), signatureKey.copyOf())
    }

    private class GroupState(
        val groupId: ByteArray,
        var epoch: Long,
        var epochSecret: ByteArray,
        var extension: ByteArray,
        val members: MutableList<MemberSlot>,
        val ownLeafPrivate: ECDH.PrivateKey,
        val ownHpkePub: ByteArray,
        var active: Boolean = true
    ) {
        fun summary(): MlsGroupSummary = MlsGroupSummary(
            groupId = groupId.copyOf(),
            epoch = epoch,
            extension = extension.copyOf(),
            members = members.map { it.toGroupMember() },
            active = active
        )
    }

    override fun createGroup(groupId: ByteArray, extension: ByteArray): MlsGroupSummary = syncLock(lock) {
        checkOpen()
        if (groupId.isEmpty()) throw SyncException("MLS groupId cannot be empty")
        val key = groupKey(groupId)
        if (key in groups) throw SyncException("MLS group already exists")
        val pair = ecdh.keyPairGenerator(EC.Curve.P256).generateKeyBlocking()
        val pubBytes = pair.publicKey.encodeToByteArrayBlocking(EC.PublicKey.Format.DER)
        val slot = MemberSlot(ownIdentityBytes, ownIdentityBytes, pubBytes)
        val state = GroupState(
            groupId = groupId.copyOf(),
            epoch = 0L,
            epochSecret = CryptographyRandom.nextBytes(SECRET_SIZE),
            extension = extension.copyOf(),
            members = mutableListOf(slot),
            ownLeafPrivate = pair.privateKey,
            ownHpkePub = pubBytes,
            active = true
        )
        groups[key] = state
        state.summary()
    }

    override fun generateKeyPackage(): ByteArray = syncLock(lock) {
        checkOpen()
        val pair = ecdh.keyPairGenerator(EC.Curve.P256).generateKeyBlocking()
        val pubBytes = pair.publicKey.encodeToByteArrayBlocking(EC.PublicKey.Format.DER)
        pendingKeyPackages[Sha256.of(pubBytes)] = pair.privateKey
        val sig = identity.sign(kpSignInput(ownIdentityBytes, pubBytes))
        cbor.encodeToByteArray(WireKeyPackage.serializer(), WireKeyPackage(ownIdentityBytes, pubBytes, sig))
    }

    override fun addMember(groupId: ByteArray, keyPackage: ByteArray, extension: ByteArray?): MlsAddResult = syncLock(lock) {
        checkOpen()
        val state = requireActiveGroup(groupId)
        val kp = decodeAndVerifyKeyPackage(keyPackage)
        if (state.members.any { it.identity.contentEquals(kp.identity) }) {
            throw SyncException("Member already in MLS group")
        }
        val fromEpoch = state.epoch
        val newEpoch = fromEpoch + 1L
        val newSecret = CryptographyRandom.nextBytes(SECRET_SIZE)
        val newExtension = extension?.copyOf() ?: state.extension.copyOf()
        val newSlot = MemberSlot(kp.identity, kp.identity, kp.hpkePub)
        val newMembers = state.members + newSlot

        val recipientShares = buildShares(newMembers, excluding = listOf(ownIdentityBytes, kp.identity), newSecret, groupId, newEpoch)
        val commit = encodeSignedCommit(
            groupId = state.groupId,
            fromEpoch = fromEpoch,
            newEpoch = newEpoch,
            newExtension = newExtension,
            members = newMembers,
            removedIdentity = null,
            shares = recipientShares
        )
        val welcomeSecret = wrapSecret(kp.hpkePub, newSecret, aadWelcome(state.groupId, newEpoch))
        val welcomeBody = WireWelcome(
            groupId = state.groupId,
            epoch = newEpoch,
            extension = newExtension,
            members = newMembers.map { it.toWire() },
            targetHpkePub = kp.hpkePub,
            ephemeralPub = welcomeSecret.ephemeralPub,
            encryptedSecret = welcomeSecret.ciphertext,
            senderIdentity = ownIdentityBytes
        )
        val welcomeSig = identity.sign(welcomeSignInput(welcomeBody))
        val welcome = cbor.encodeToByteArray(WireWelcomeEnvelope.serializer(), WireWelcomeEnvelope(welcomeBody, welcomeSig))

        state.epoch = newEpoch
        state.epochSecret = newSecret
        state.extension = newExtension
        state.members.add(newSlot)
        MlsAddResult(commit, welcome, state.summary())
    }

    override fun removeMember(groupId: ByteArray, memberIdentity: ByteArray, extension: ByteArray?): MlsCommitResult = syncLock(lock) {
        checkOpen()
        val state = requireActiveGroup(groupId)
        if (memberIdentity.contentEquals(ownIdentityBytes)) throw SyncException("Cannot remove self from MLS group")
        val targetIndex = state.members.indexOfFirst { it.identity.contentEquals(memberIdentity) }
        if (targetIndex < 0) throw SyncException("Member not found in MLS group")

        val fromEpoch = state.epoch
        val newEpoch = fromEpoch + 1L
        val newSecret = CryptographyRandom.nextBytes(SECRET_SIZE)
        val newExtension = extension?.copyOf() ?: state.extension.copyOf()
        val remaining = state.members.filterNot { it.identity.contentEquals(memberIdentity) }

        val recipientShares = buildShares(remaining, excluding = listOf(ownIdentityBytes), newSecret, groupId, newEpoch)
        val commit = encodeSignedCommit(
            groupId = state.groupId,
            fromEpoch = fromEpoch,
            newEpoch = newEpoch,
            newExtension = newExtension,
            members = remaining,
            removedIdentity = memberIdentity,
            shares = recipientShares
        )

        state.epoch = newEpoch
        state.epochSecret = newSecret
        state.extension = newExtension
        state.members.clear()
        state.members.addAll(remaining)
        MlsCommitResult(commit, state.summary())
    }

    override fun updateExtension(groupId: ByteArray, extension: ByteArray): MlsCommitResult = syncLock(lock) {
        checkOpen()
        val state = requireActiveGroup(groupId)
        val fromEpoch = state.epoch
        val newEpoch = fromEpoch + 1L
        val newSecret = CryptographyRandom.nextBytes(SECRET_SIZE)
        val newExtension = extension.copyOf()

        val recipientShares = buildShares(state.members, excluding = listOf(ownIdentityBytes), newSecret, groupId, newEpoch)
        val commit = encodeSignedCommit(
            groupId = state.groupId,
            fromEpoch = fromEpoch,
            newEpoch = newEpoch,
            newExtension = newExtension,
            members = state.members,
            removedIdentity = null,
            shares = recipientShares
        )

        state.epoch = newEpoch
        state.epochSecret = newSecret
        state.extension = newExtension
        MlsCommitResult(commit, state.summary())
    }

    override fun joinFromWelcome(welcome: ByteArray): MlsGroupSummary = syncLock(lock) {
        checkOpen()
        if (welcome.isEmpty() || welcome.size > MAX_WIRE_BYTES || !cborNestsWithin(welcome, 16)) {
            throw SyncException("Malformed MLS welcome")
        }
        val envelope = cbor.decodeFromByteArray(WireWelcomeEnvelope.serializer(), welcome)
        val body = envelope.body
        val senderId = body.senderIdentity.decodeToString()
        if (!DeviceIdentity.verify(senderId, welcomeSignInput(body), envelope.signature)) {
            throw SyncException("Invalid MLS welcome signature")
        }
        if (body.members.none { it.identity.contentEquals(ownIdentityBytes) }) {
            throw SyncException("MLS welcome does not include this device")
        }
        val key = groupKey(body.groupId)
        if (key in groups) throw SyncException("MLS group already exists")
        val privKey = pendingKeyPackages.remove(Sha256.of(body.targetHpkePub))
            ?: throw SyncException("Unknown MLS key package for welcome")
        val secret = unwrapSecret(privKey, body.ephemeralPub, body.encryptedSecret, aadWelcome(body.groupId, body.epoch))
        val slots = body.members.map { MemberSlot(it.identity, it.signatureKey, it.hpkePub) }.toMutableList()
        val state = GroupState(
            groupId = body.groupId.copyOf(),
            epoch = body.epoch,
            epochSecret = secret,
            extension = body.extension.copyOf(),
            members = slots,
            ownLeafPrivate = privKey,
            ownHpkePub = body.targetHpkePub.copyOf(),
            active = true
        )
        groups[key] = state
        state.summary()
    }

    override fun encryptApplication(groupId: ByteArray, plaintext: ByteArray): ByteArray = syncLock(lock) {
        checkOpen()
        val state = requireActiveGroup(groupId)
        val appKey = aesGcm.keyDecoder().decodeFromByteArrayBlocking(AES.Key.Format.RAW, deriveSubkey(state.epochSecret, "pb-mls/app"))
        val cipher = appKey.cipher().encryptBlocking(plaintext, aadApp(state.groupId, state.epoch, ownIdentityBytes))
        val wire = WireMessage.App(state.groupId, state.epoch, ownIdentityBytes, cipher)
        cbor.encodeToByteArray(WireMessage.serializer(), wire)
    }

    override fun processMessage(groupId: ByteArray, message: ByteArray, expectedCommitter: ByteArray?): MlsProcessed = syncLock(lock) {
        checkOpen()
        if (message.isEmpty() || message.size > MAX_WIRE_BYTES || !cborNestsWithin(message, 16)) {
            throw SyncException("Malformed MLS protocol message")
        }
        val state = groups[groupKey(groupId)] ?: throw SyncException("Unknown MLS group")
        return when (val wire = cbor.decodeFromByteArray(WireMessage.serializer(), message)) {
            is WireMessage.App -> processApplication(state, wire)
            is WireMessage.Commit -> processCommit(state, wire, expectedCommitter)
        }
    }

    override fun exportSecret(groupId: ByteArray, label: String, context: ByteArray, length: Int): ByteArray = syncLock(lock) {
        checkOpen()
        val state = requireActiveGroup(groupId)
        require(length in 1..4096) { "Invalid exported secret length: $length" }
        val prk = hmac.keyDecoder(SHA256).decodeFromByteArrayBlocking(HMAC.Key.Format.RAW, state.epochSecret)
        val out = ByteArray(length)
        var offset = 0
        var counter = 0
        while (offset < length) {
            val input = "pb-mls/export|${label.length}:$label|${context.size}|".encodeToByteArray() + context + byteArrayOf(counter.toByte())
            val block = prk.signatureGenerator().generateSignatureBlocking(input)
            val take = minOf(block.size, length - offset)
            block.copyInto(out, offset, 0, take)
            offset += take
            counter++
        }
        out
    }

    override fun groupInfo(groupId: ByteArray): MlsGroupSummary? = syncLock(lock) {
        checkOpen()
        groups[groupKey(groupId)]?.summary()
    }

    override fun deleteGroup(groupId: ByteArray) {
        syncLock(lock) {
            groups.remove(groupKey(groupId))
        }
    }

    override fun close() {
        syncLock(lock) {
            closed = true
            groups.clear()
            pendingKeyPackages.clear()
        }
    }

    private fun checkOpen() {
        if (closed) throw SyncException("MLS service is closed")
    }

    private fun processApplication(state: GroupState, app: WireMessage.App): MlsProcessed {
        if (!app.groupId.contentEquals(state.groupId)) throw SyncException("MLS group mismatch")
        if (!state.active) throw SyncException("MLS group is inactive")
        if (app.senderIdentity.contentEquals(ownIdentityBytes)) return MlsProcessed.IgnoredOwnMessage
        if (app.epoch != state.epoch) throw SyncException("MLS epoch mismatch")
        val member = state.members.firstOrNull { it.identity.contentEquals(app.senderIdentity) }
            ?: throw SyncException("Sender is not an active member of MLS group")
        val appKey = aesGcm.keyDecoder().decodeFromByteArrayBlocking(AES.Key.Format.RAW, deriveSubkey(state.epochSecret, "pb-mls/app"))
        val plaintext = try {
            appKey.cipher().decryptBlocking(app.ciphertext, aadApp(state.groupId, state.epoch, app.senderIdentity))
        } catch (e: Exception) {
            throw SyncException("Cannot decrypt MLS application message", e)
        }
        return MlsProcessed.Application(member.identity.copyOf(), member.signatureKey.copyOf(), app.epoch, plaintext)
    }

    private fun processCommit(state: GroupState, wire: WireMessage.Commit, expectedCommitter: ByteArray?): MlsProcessed {
        val body = wire.body
        if (!body.groupId.contentEquals(state.groupId)) throw SyncException("MLS group mismatch")
        val senderId = body.senderIdentity.decodeToString()
        if (!DeviceIdentity.verify(senderId, commitSignInput(body), wire.signature)) {
            throw SyncException("Invalid MLS commit signature")
        }
        if (state.members.none { it.identity.contentEquals(body.senderIdentity) }) {
            throw SyncException("Commit sender is not a member of the MLS group")
        }
        if (expectedCommitter != null && !body.senderIdentity.contentEquals(expectedCommitter)) {
            throw SyncException("Commit sender is not the group owner")
        }
        if (body.senderIdentity.contentEquals(ownIdentityBytes)) return MlsProcessed.IgnoredOwnMessage
        if (!state.active) throw SyncException("MLS group is inactive")
        if (body.fromEpoch != state.epoch) throw SyncException("MLS commit epoch mismatch: expected ${state.epoch}, got ${body.fromEpoch}")

        if (body.removedIdentity?.contentEquals(ownIdentityBytes) == true) {
            state.epoch = body.newEpoch
            state.epochSecret = ByteArray(SECRET_SIZE)
            state.extension = body.newExtension.copyOf()
            state.members.clear()
            state.members.addAll(body.members.map { MemberSlot(it.identity, it.signatureKey, it.hpkePub) })
            state.active = false
            return MlsProcessed.Commit(state.summary(), selfRemoved = true)
        }

        val share = body.shares.firstOrNull { it.recipientIdentity.contentEquals(ownIdentityBytes) }
            ?: throw SyncException("MLS commit missing recipient share for this device")
        val nextSecret = unwrapSecret(state.ownLeafPrivate, share.ephemeralPub, share.encryptedSecret, aadCommit(state.groupId, body.newEpoch))
        state.epoch = body.newEpoch
        state.epochSecret = nextSecret
        state.extension = body.newExtension.copyOf()
        state.members.clear()
        state.members.addAll(body.members.map { MemberSlot(it.identity, it.signatureKey, it.hpkePub) })
        return MlsProcessed.Commit(state.summary(), selfRemoved = false)
    }

    private fun requireActiveGroup(groupId: ByteArray): GroupState {
        val state = groups[groupKey(groupId)] ?: throw SyncException("Unknown MLS group")
        if (!state.active) throw SyncException("MLS group is inactive")
        return state
    }

    private fun decodeAndVerifyKeyPackage(bytes: ByteArray): WireKeyPackage {
        if (bytes.isEmpty() || bytes.size > MAX_WIRE_BYTES || !cborNestsWithin(bytes, 8)) {
            throw SyncException("Malformed MLS key package")
        }
        val kp = cbor.decodeFromByteArray(WireKeyPackage.serializer(), bytes)
        val kpDevice = kp.identity.decodeToString()
        if (!DeviceIdentity.verify(kpDevice, kpSignInput(kp.identity, kp.hpkePub), kp.signature)) {
            throw SyncException("Invalid MLS key package signature")
        }
        return kp
    }

    private fun buildShares(
        members: List<MemberSlot>,
        excluding: List<ByteArray>,
        newSecret: ByteArray,
        groupId: ByteArray,
        newEpoch: Long
    ): List<WireShare> = members.mapNotNull { slot ->
        if (excluding.any { it.contentEquals(slot.identity) }) return@mapNotNull null
        val wrapped = wrapSecret(slot.hpkePub, newSecret, aadCommit(groupId, newEpoch))
        WireShare(slot.identity, wrapped.ephemeralPub, wrapped.ciphertext)
    }

    private fun encodeSignedCommit(
        groupId: ByteArray,
        fromEpoch: Long,
        newEpoch: Long,
        newExtension: ByteArray,
        members: List<MemberSlot>,
        removedIdentity: ByteArray?,
        shares: List<WireShare>
    ): ByteArray {
        val body = WireCommitBody(
            groupId = groupId,
            fromEpoch = fromEpoch,
            newEpoch = newEpoch,
            newExtension = newExtension,
            members = members.map { it.toWire() },
            removedIdentity = removedIdentity,
            shares = shares,
            senderIdentity = ownIdentityBytes
        )
        val sig = identity.sign(commitSignInput(body))
        return cbor.encodeToByteArray(WireMessage.serializer(), WireMessage.Commit(body, sig))
    }

    private class WrappedSecret(val ephemeralPub: ByteArray, val ciphertext: ByteArray)

    private fun wrapSecret(recipientHpkePub: ByteArray, secret: ByteArray, aad: ByteArray): WrappedSecret {
        val recipientPub = ecdh.publicKeyDecoder(EC.Curve.P256).decodeFromByteArrayBlocking(EC.PublicKey.Format.DER, recipientHpkePub)
        val ephemeral = ecdh.keyPairGenerator(EC.Curve.P256).generateKeyBlocking()
        val shared = ephemeral.privateKey.sharedSecretGenerator().generateSharedSecretToByteArrayBlocking(recipientPub)
        val wrapKey = aesGcm.keyDecoder().decodeFromByteArrayBlocking(AES.Key.Format.RAW, deriveSubkey(shared, "pb-mls/wrap"))
        val ciphertext = wrapKey.cipher().encryptBlocking(secret, aad)
        return WrappedSecret(ephemeral.publicKey.encodeToByteArrayBlocking(EC.PublicKey.Format.DER), ciphertext)
    }

    private fun unwrapSecret(recipientPriv: ECDH.PrivateKey, ephemeralPub: ByteArray, ciphertext: ByteArray, aad: ByteArray): ByteArray {
        val ephPub = ecdh.publicKeyDecoder(EC.Curve.P256).decodeFromByteArrayBlocking(EC.PublicKey.Format.DER, ephemeralPub)
        val shared = recipientPriv.sharedSecretGenerator().generateSharedSecretToByteArrayBlocking(ephPub)
        val wrapKey = aesGcm.keyDecoder().decodeFromByteArrayBlocking(AES.Key.Format.RAW, deriveSubkey(shared, "pb-mls/wrap"))
        return try {
            wrapKey.cipher().decryptBlocking(ciphertext, aad)
        } catch (e: Exception) {
            throw SyncException("Cannot unwrap MLS epoch secret", e)
        }
    }

    private fun deriveSubkey(secret: ByteArray, label: String): ByteArray {
        val key = hmac.keyDecoder(SHA256).decodeFromByteArrayBlocking(HMAC.Key.Format.RAW, secret)
        return key.signatureGenerator().generateSignatureBlocking(label.encodeToByteArray())
    }

    private fun groupKey(groupId: ByteArray): String = Sha256.of(groupId)

    private fun kpSignInput(identity: ByteArray, hpkePub: ByteArray): ByteArray =
        "pb-mls/kp|${identity.size}|".encodeToByteArray() + identity + hpkePub

    private fun commitSignInput(body: WireCommitBody): ByteArray =
        "pb-mls/commit|".encodeToByteArray() + cbor.encodeToByteArray(WireCommitBody.serializer(), body)

    private fun welcomeSignInput(body: WireWelcome): ByteArray =
        "pb-mls/welcome|".encodeToByteArray() + cbor.encodeToByteArray(WireWelcome.serializer(), body)

    private fun aadWelcome(groupId: ByteArray, epoch: Long): ByteArray =
        "pb-mls/welcome|$epoch|".encodeToByteArray() + groupId

    private fun aadCommit(groupId: ByteArray, epoch: Long): ByteArray =
        "pb-mls/commit|$epoch|".encodeToByteArray() + groupId

    private fun aadApp(groupId: ByteArray, epoch: Long, sender: ByteArray): ByteArray =
        "pb-mls/app|$epoch|${groupId.size}|".encodeToByteArray() + groupId + sender

    @Serializable
    private class WireKeyPackage(
        @ByteString val identity: ByteArray,
        @ByteString val hpkePub: ByteArray,
        @ByteString val signature: ByteArray
    )

    @Serializable
    private class WireMember(
        @ByteString val identity: ByteArray,
        @ByteString val signatureKey: ByteArray,
        @ByteString val hpkePub: ByteArray
    )

    @Serializable
    private class WireShare(
        @ByteString val recipientIdentity: ByteArray,
        @ByteString val ephemeralPub: ByteArray,
        @ByteString val encryptedSecret: ByteArray
    )

    @Serializable
    private class WireWelcome(
        @ByteString val groupId: ByteArray,
        val epoch: Long,
        @ByteString val extension: ByteArray,
        val members: List<WireMember>,
        @ByteString val targetHpkePub: ByteArray,
        @ByteString val ephemeralPub: ByteArray,
        @ByteString val encryptedSecret: ByteArray,
        @ByteString val senderIdentity: ByteArray
    )

    @Serializable
    private class WireWelcomeEnvelope(
        val body: WireWelcome,
        @ByteString val signature: ByteArray
    )

    @Serializable
    private class WireCommitBody(
        @ByteString val groupId: ByteArray,
        val fromEpoch: Long,
        val newEpoch: Long,
        @ByteString val newExtension: ByteArray,
        val members: List<WireMember>,
        @ByteString val removedIdentity: ByteArray? = null,
        val shares: List<WireShare>,
        @ByteString val senderIdentity: ByteArray
    )

    @Serializable
    private sealed interface WireMessage {
        @Serializable
        @SerialName("app")
        class App(
            @ByteString val groupId: ByteArray,
            val epoch: Long,
            @ByteString val senderIdentity: ByteArray,
            @ByteString val ciphertext: ByteArray
        ) : WireMessage

        @Serializable
        @SerialName("commit")
        class Commit(
            val body: WireCommitBody,
            @ByteString val signature: ByteArray
        ) : WireMessage
    }

    private companion object {
        const val SECRET_SIZE = 32
        const val MAX_WIRE_BYTES = 2 * 1024 * 1024
        val cbor = Cbor { ignoreUnknownKeys = true }
    }
}
