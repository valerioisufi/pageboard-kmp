package io.github.valerioisufi.pageboard.sync

import io.github.valerioisufi.pageboard.model.change.DocumentSnapshot
import io.github.valerioisufi.pageboard.model.change.Operation
import io.github.valerioisufi.pageboard.store.space.CatalogOperation
import io.github.valerioisufi.pageboard.sync.protocol.DeviceAddress
import io.github.valerioisufi.pageboard.sync.protocol.DeviceIdentity
import io.github.valerioisufi.pageboard.sync.protocol.Membership
import io.github.valerioisufi.pageboard.sync.protocol.SealedOperation
import io.github.valerioisufi.pageboard.sync.protocol.PROTOCOL_VERSION
import io.github.valerioisufi.pageboard.sync.protocol.Placement
import io.github.valerioisufi.pageboard.sync.protocol.SignedMembership
import io.github.valerioisufi.pageboard.sync.protocol.SyncException
import io.github.valerioisufi.pageboard.sync.protocol.cborNestsWithin
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.cbor.ByteString
import kotlinx.serialization.cbor.Cbor

/**
 * The messages the devices exchange about a document. Each side first challenges the other one
 * ([Challenge]) and says who it is, proving it, and what it has ([Hello]); the membership signed
 * by the owner goes to the side with an older one ([MembershipMessage]), and only the members go
 * on (a device joining with an invitation is admitted by the owner via [MlsWelcome], or refused,
 * [JoinRefused]); epoch transitions travel as [MlsCommit]; then each sends the other what it misses
 * ([Snapshot] for a device without the document, [Operations]), then the operations as they are made;
 * document, [Operations]), then the operations as they are made; the files of the resources are
 * asked for and sent apart ([ResourceRequest], [ResourceChunk]); where each device is goes
 * along ([PresenceMessage]), and where each member can be reached ([DeviceAddresses]); a
 * connection silent for a while says it is still there ([Ping]).
 */
@Serializable
internal sealed interface SyncMessage

/** A random [nonce] the other device signs in its [Hello] (a recorded hello cannot be replayed). */
@Serializable
@SerialName("challenge")
internal class Challenge(val nonce: ByteArray) : SyncMessage

/**
 * The device [device] ([DeviceIdentity.publicKey], [proof]: its signature of the challenge of the
 * other device, see [helloProof]) named [name], with the operations it has applied
 * ([versionVector]); [hasDocument] is `false` for a device joining a document it does not have
 * yet. [membershipVersion] and [epoch]: the membership and the key it has. [addresses]: where it
 * can be reached (see [DeviceAddress]).
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
@SerialName("hello")
internal class Hello(
    val name: String,
    val versionVector: Map<String, Long>,
    val hasDocument: Boolean,
    val device: String,
    val proof: ByteArray,
    val membershipVersion: Long = 0,
    val epoch: Int = 0,
    val addresses: List<DeviceAddress> = emptyList(),
    @ByteString
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val keyPackage: ByteArray = ByteArray(0)
) : SyncMessage

/** The bytes a device signs in its [Hello]: the [nonce] of the other one, the [tag] of the connection and who it is. */
internal fun helloProof(nonce: ByteArray, tag: String, device: String): ByteArray =
    "pageboard-sync/hello|$tag|$device|".encodeToByteArray() + nonce

/** The membership of the document as signed by its owner (see [Membership]). */
@Serializable
@SerialName("membership")
internal class MembershipMessage(val membership: SignedMembership) : SyncMessage

/**
 * The membership of another access of the document of the connection (its own sharing, or a
 * shared folder it is in), signed by its [owner], for the devices not in that access to check the
 * operations of its members (see `docs/plans/shared-access.md`). Taken only anchored in what the
 * device trusts already, with the [placement] that put the item in the folder, when a member did.
 */
@Serializable
@SerialName("accessMembership")
internal class AccessMembership(val membership: SignedMembership, val owner: String, val placement: Placement? = null) : SyncMessage

/** Asks for the membership, more recent than the [version] of this device (e.g. operations of a device it does not know). */
@Serializable
@SerialName("membershipQuery")
internal data class MembershipQuery(val version: Long) : SyncMessage

/** The owner admits the device joining using an MLS Welcome and owner-signed membership. */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
@SerialName("mlsWelcome")
internal class MlsWelcome(@ByteString val welcome: ByteArray, val membership: SignedMembership) : SyncMessage

/** The owner refused the device joining. */
@Serializable
@SerialName("joinRefused")
internal data object JoinRefused : SyncMessage

/** An MLS group commit advancing from [fromEpoch] together with the owner-signed membership. */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
@SerialName("mlsCommit")
internal class MlsCommit(
    val fromEpoch: Int,
    @ByteString val commit: ByteArray,
    val membership: SignedMembership
) : SyncMessage

/** The device leaves the document (the owner removes it). */
@Serializable
@SerialName("leave")
internal data object Leave : SyncMessage

/** The operations every member has, as far as this device knows (by [DeviceIdentity.publicKey]). */
@Serializable
@SerialName("versions")
internal data class KnownVersions(val versions: Map<String, Map<String, Long>>) : SyncMessage

/**
 * The whole document, for a device that does not have it: with the operations [base] whose
 * changes it holds and that the log no longer has (see `DocumentStore.compactOperations`); the
 * operations after them follow.
 */
@Serializable
@SerialName("snapshot")
internal data class Snapshot(val snapshot: DocumentSnapshot, val base: Map<String, Long> = emptyMap()) : SyncMessage

/**
 * Operations, in the order they are to be applied (the order of their stamps), sealed with the key
 * of the document: what a relay could keep without reading it (see [SealedOperation]).
 */
@Serializable
@SerialName("operations")
internal class Operations(val operations: List<SealedOperation>) : SyncMessage

/**
 * Changes of the catalog of a shared folder (see `docs/plans/shared-folders.md`), on a connection about
 * the folder, in the order of their stamps, sealed with the key of the folder and signed by their
 * authors as the operations of the documents ([SealedOperation], see `OperationProof.signCatalog`).
 */
@Serializable
@SerialName("catalogOperations")
internal class CatalogOperations(val operations: List<SealedOperation>) : SyncMessage

/**
 * What each document of a shared folder is at on the device sending it ([heads]: by document, a hash
 * of its version vector and of the versions of its items, see `SyncEngine`): the devices connect
 * about the documents whose heads differ only.
 */
@Serializable
@SerialName("documentHeads")
internal class DocumentHeads(val heads: Map<String, String>) : SyncMessage

/** Asks for the file of the resource [id], from its byte [from] (a transfer interrupted goes on). */
@Serializable
internal data class ResourceAsk(val id: String, val from: Long = 0)

/** Asks for the files of the resources [asks]. */
@Serializable
@SerialName("resourceRequest")
internal data class ResourceRequest(val asks: List<ResourceAsk>) : SyncMessage

/**
 * A part of the file of the resource [id] ([total] bytes, named with [extension]): its bytes from
 * [offset], as a byte string (since protocol 2: an array of numbers before, decoded one at a time).
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
@SerialName("resourceChunk")
internal class ResourceChunk(
    val id: String,
    val extension: String,
    val offset: Long,
    val total: Long,
    @ByteString val bytes: ByteArray
) : SyncMessage

/** The file of the resource [id] is not on the device asked for it. */
@Serializable
@SerialName("resourceMissing")
internal data class ResourceMissing(val id: String) : SyncMessage

/**
 * Where a device is on the document (never stored, see [Presence]): its [presence] has the
 * inputs of its stroke from [inkFrom] (the ones before were sent already), not the text it is
 * writing when [textKept] nor the elements it selected when [selectionKept] (the same as before).
 */
@Serializable
internal data class PresenceContent(
    val presence: Presence,
    val inkFrom: Int = 0,
    val textKept: Boolean = false,
    val selectionKept: Boolean = false
)

/**
 * The presence of the device [device] ([PresenceContent], its CBOR in [content]) signed by it
 * ([proof], see [presenceProof]): relayed as it came, so that every device checks who made it
 * (since protocol 6, `docs/plans/protocol-6.md`).
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
@SerialName("presence")
internal class PresenceMessage(
    @ByteString val content: ByteArray,
    val device: String,
    @ByteString val proof: ByteArray
) : SyncMessage

/** The bytes a device signs for its presence [content] on the document [documentId]. */
internal fun presenceProof(documentId: String, content: ByteArray): ByteArray =
    "pageboard-sync/$PROTOCOL_VERSION/presence|$documentId|".encodeToByteArray() + content

/**
 * The items beside the document this device has ([io.github.valerioisufi.pageboard.model.DocumentAttachments]),
 * with their versions signed by the devices that made them ([ItemVersion], since protocol 6): all
 * of them once the operations are exchanged, then each one as it changes.
 */
@Serializable
@SerialName("attachments")
internal class AttachmentVersions(val versions: Map<String, ItemVersion>) : SyncMessage

/** Asks for the item [key] at [version] from its byte [from] (a transfer interrupted goes on). */
@Serializable
internal data class AttachmentAsk(val key: String, val version: String, val from: Long = 0)

/** Asks for the items [asks] beside the document. */
@Serializable
@SerialName("attachmentRequest")
internal data class AttachmentRequest(val asks: List<AttachmentAsk>) : SyncMessage

/**
 * A part of the item [key] beside the document at [version] ([size] bytes): its bytes from
 * [offset], as a byte string (since protocol 2).
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
@SerialName("attachmentPart")
internal class AttachmentPart(
    val key: String,
    val version: String,
    val offset: Long,
    val size: Long,
    @ByteString val bytes: ByteArray
) : SyncMessage

/**
 * Where members of the document can be reached (signed by each one, see [DeviceAddress]): the
 * ones this device knows once the other one is admitted, then each one as it changes, relayed.
 */
@Serializable
@SerialName("addresses")
internal class DeviceAddresses(val addresses: List<DeviceAddress>) : SyncMessage

/** Why a device closes a connection, when the other one can act on it (see [Closing]). */
@Serializable
internal enum class ClosingReason {
    /** Changes of the other device stamped more than an hour ahead of the clock here (`RefusedChanges.Reason.CLOCK_AHEAD`). */
    CLOCK_AHEAD
}

/** The device closes the connection for [reason], sent before it does (since protocol 6). */
@Serializable
@SerialName("closing")
internal data class Closing(val reason: ClosingReason) : SyncMessage

/** A connection with nothing to send says it is still there (see [SyncEngine]). */
@Serializable
@SerialName("ping")
internal data object Ping : SyncMessage

/** The binary form of the frames (CBOR). */
@OptIn(ExperimentalSerializationApi::class)
internal object SyncCodec {
    private val cbor = Cbor { ignoreUnknownKeys = true }

    fun encode(message: SyncMessage): ByteArray = cbor.encodeToByteArray(SyncMessage.serializer(), message)

    /**
     * The message of [frame], or `null` for a message this version does not know: anything that is
     * not one, nested too deep (see [cborNestsWithin]) or not decoded for any reason.
     */
    fun decode(frame: ByteArray): SyncMessage? = try {
        decodeOrThrow(frame)
    } catch (_: Exception) {
        null
    }

    fun decodeOrThrow(frame: ByteArray): SyncMessage {
        if (!cborNestsWithin(frame, MAX_NESTING)) throw SerializationException("Not a message, or nested too deep")
        return cbor.decodeFromByteArray(SyncMessage.serializer(), frame)
    }

    /** The content of a [PresenceMessage]. */
    fun encodePresence(content: PresenceContent): ByteArray = cbor.encodeToByteArray(PresenceContent.serializer(), content)

    /** The presence of [bytes], or `null` for anything that is not one, nested too deep or not decoded. */
    fun decodePresence(bytes: ByteArray): PresenceContent? = try {
        if (!cborNestsWithin(bytes, MAX_NESTING)) null else cbor.decodeFromByteArray(PresenceContent.serializer(), bytes)
    } catch (_: Exception) {
        null
    }

    /** The content of a [SealedOperation]. */
    fun encodeOperation(operation: Operation): ByteArray = cbor.encodeToByteArray(Operation.serializer(), operation)

    /**
     * The operation of [bytes].
     *
     * @throws SyncException for anything that is not one, nested too deep or not decoded.
     */
    fun decodeOperation(bytes: ByteArray): Operation {
        if (!cborNestsWithin(bytes, MAX_NESTING)) throw SyncException("An operation not understood, or nested too deep")
        return try {
            cbor.decodeFromByteArray(Operation.serializer(), bytes)
        } catch (e: Exception) {
            throw SyncException("An operation not understood", e)
        }
    }

    /** The content of a [SealedOperation] of the catalog of a shared folder. */
    fun encodeCatalogOperation(operation: CatalogOperation): ByteArray = cbor.encodeToByteArray(CatalogOperation.serializer(), operation)

    /**
     * The change of a catalog of [bytes].
     *
     * @throws SyncException for anything that is not one, nested too deep or not decoded.
     */
    fun decodeCatalogOperation(bytes: ByteArray): CatalogOperation {
        if (!cborNestsWithin(bytes, MAX_NESTING)) throw SyncException("A change of a folder not understood, or nested too deep")
        return try {
            cbor.decodeFromByteArray(CatalogOperation.serializer(), bytes)
        } catch (e: Exception) {
            throw SyncException("A change of a folder not understood", e)
        }
    }

    /**
     * The deepest nesting of a frame or an operation: far more than the applications make (a
     * composite change of composite changes nests about four levels each), far less than what
     * would run out of the stack of a thread decoding it.
     */
    private const val MAX_NESTING = 200
}
