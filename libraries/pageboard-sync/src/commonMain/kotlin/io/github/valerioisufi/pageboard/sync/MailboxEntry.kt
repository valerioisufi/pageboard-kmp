package io.github.valerioisufi.pageboard.sync

import io.github.valerioisufi.pageboard.sync.protocol.Placement
import io.github.valerioisufi.pageboard.sync.protocol.SealedOperation
import io.github.valerioisufi.pageboard.sync.protocol.SignedMembership
import io.github.valerioisufi.pageboard.sync.protocol.SignedSnapshot
import io.github.valerioisufi.pageboard.sync.protocol.SignedVersions
import io.github.valerioisufi.pageboard.sync.protocol.SyncException
import io.github.valerioisufi.pageboard.sync.protocol.cborNestsWithin
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.cbor.ByteString
import kotlinx.serialization.cbor.Cbor

/**
 * What a device leaves in the mailbox of an access for the other devices of it (GRASP
 * Polymorphism, see `docs/plans/store-and-forward-relay.md`, "What a device leaves"): each kind is
 * taken as the message of a connection it stands for, through the same checks.
 */
@Serializable
internal sealed interface MailboxEntry

/**
 * Operations of the document [documentId], each sealed with the key the access gives the document
 * and signed by its author: what a connection of the access carries ([Operations]).
 */
@Serializable
@SerialName("operations")
internal class OperationsEntry(val documentId: String, val operations: List<SealedOperation>) : MailboxEntry

/** Changes of the catalog of the shared folder of the mailbox, sealed and signed as on a connection ([CatalogOperations]). */
@Serializable
@SerialName("catalogOperations")
internal class CatalogEntry(val operations: List<SealedOperation>) : MailboxEntry

/** The latest membership of the access, signed by its owner ([MembershipMessage]): in the slot [MEMBERSHIP_SLOT]. */
@Serializable
@SerialName("membership")
internal class MembershipEntry(val membership: SignedMembership) : MailboxEntry

/** An MLS commit advancing the group from [fromEpoch] to the next epoch for offline members. */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
@SerialName("mlsCommit")
internal class MlsCommitEntry(
    val fromEpoch: Int,
    @ByteString val commit: ByteArray,
    val membership: SignedMembership
) : MailboxEntry

/**
 * The membership of another access of the document [documentId] ([AccessMembership]), signed by
 * its [owner]: in the slot [accessSlot] of the document and of that access.
 */
@Serializable
@SerialName("accessMembership")
internal class AccessMembershipEntry(
    val documentId: String,
    val membership: SignedMembership,
    val owner: String,
    val placement: Placement? = null
) : MailboxEntry

/** What a device has of the documents of the access, signed by it ([SignedVersions]): in the slot [versionsSlot] of that device. */
@Serializable
@SerialName("versions")
internal class VersionsEntry(val versions: SignedVersions) : MailboxEntry

/** A document new to the others, signed by its giver ([SignedSnapshot]). */
@Serializable
@SerialName("snapshot")
internal class SnapshotEntry(val snapshot: SignedSnapshot) : MailboxEntry

/**
 * The part [index] of [count] of the entry [entry] (a random identifier), larger than a record
 * ([MailboxCodec.MAX_ENTRY] at most): the entry is taken once its parts are all here.
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
@SerialName("part")
internal class PartEntry(val entry: String, val index: Int, val count: Int, @ByteString val bytes: ByteArray) : MailboxEntry

/** A record of a mailbox before it is sealed ([io.github.valerioisufi.pageboard.sync.protocol.RecordSeal]): its entries. */
@Serializable
internal class MailboxRecord(val entries: List<MailboxEntry>)

/** The slot of the membership of the access. */
internal const val MEMBERSHIP_SLOT: String = "membership"

/** The slot of the membership of the access [sharing] of the document [documentId] (see [AccessMembershipEntry]). */
internal fun accessSlot(documentId: String, sharing: String?): String {
    val of = sharing.orEmpty()
    return "access|${documentId.length}:$documentId|${of.length}:$of"
}

/** The slot of what the device [device] has (see [VersionsEntry]). */
internal fun versionsSlot(device: String): String = "versions|$device"

/** The binary form of the records (CBOR), checked as the frames of a connection. */
@OptIn(ExperimentalSerializationApi::class)
internal object MailboxCodec {
    private val cbor = Cbor { ignoreUnknownKeys = true }

    fun encode(record: MailboxRecord): ByteArray = cbor.encodeToByteArray(MailboxRecord.serializer(), record)

    fun encodeEntry(entry: MailboxEntry): ByteArray = cbor.encodeToByteArray(MailboxEntry.serializer(), entry)

    /**
     * The record of [bytes].
     *
     * @throws SyncException for anything that is not one, nested too deep or not decoded.
     */
    fun decode(bytes: ByteArray): MailboxRecord {
        if (!cborNestsWithin(bytes, MAX_NESTING)) throw SyncException("A record not understood, or nested too deep")
        return try {
            cbor.decodeFromByteArray(MailboxRecord.serializer(), bytes)
        } catch (e: Exception) {
            throw SyncException("A record not understood", e)
        }
    }

    /**
     * The entry of [bytes] (the parts of one put together).
     *
     * @throws SyncException for anything that is not one, nested too deep or not decoded.
     */
    fun decodeEntry(bytes: ByteArray): MailboxEntry {
        if (!cborNestsWithin(bytes, MAX_NESTING)) throw SyncException("An entry not understood, or nested too deep")
        return try {
            cbor.decodeFromByteArray(MailboxEntry.serializer(), bytes)
        } catch (e: Exception) {
            throw SyncException("An entry not understood", e)
        }
    }

    /** The largest entry, in parts beyond a record: 64 MiB. */
    const val MAX_ENTRY: Int = 64 * 1024 * 1024

    /** As the frames of a connection (see [SyncCodec]). */
    private const val MAX_NESTING = 200
}
