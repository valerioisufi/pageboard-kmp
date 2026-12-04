package io.github.valerioisufi.pageboard.sync

import io.github.valerioisufi.pageboard.store.PreferenceStore
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

/**
 * Where this device is in a mailbox (GRASP Information Expert, see
 * `docs/plans/store-and-forward-relay.md`, "Storage"): the position read up to ([read]), the one
 * acknowledged to the store ([acknowledged]), the positions of what waits to be read again
 * ([rereads]), the reader this device acknowledges as ([reader], 16 random bytes in hexadecimal),
 * and what the mailbox has as far as this device knows: the last operation of each replica by
 * document ([operations]), of the catalog ([catalog]), and the version of what each slot holds
 * ([slots], by the name of the slot).
 */
@Serializable
public class MailboxCursor(
    public val read: Long = 0,
    public val acknowledged: Long = 0,
    public val rereads: List<Long> = emptyList(),
    public val reader: String = "",
    public val operations: Map<String, Map<String, Long>> = emptyMap(),
    public val catalog: Map<String, Long> = emptyMap(),
    public val slots: Map<String, Long> = emptyMap()
) {
    internal fun copy(
        read: Long = this.read,
        acknowledged: Long = this.acknowledged,
        rereads: List<Long> = this.rereads,
        reader: String = this.reader,
        operations: Map<String, Map<String, Long>> = this.operations,
        catalog: Map<String, Long> = this.catalog,
        slots: Map<String, Long> = this.slots
    ): MailboxCursor = MailboxCursor(read, acknowledged, rereads, reader, operations, catalog, slots)
}

/**
 * Keeps the cursors of the mailboxes this device reads, by the identifier of the mailbox (GRASP
 * Protected Variations: the engine does not know where), from one start of the application to the
 * next. The engine reads them all before a visit and gives them all after it.
 */
public interface MailboxCursors {
    /** The cursors kept. */
    public suspend fun load(): Map<String, MailboxCursor>

    /** Keeps [cursors], all of them (they replace the ones kept). */
    public suspend fun save(cursors: Map<String, MailboxCursor>)
}

/** [MailboxCursors] in memory: the tests, an application keeping nothing (every visit reads the mailboxes from their oldest record). */
public class InMemoryMailboxCursors : MailboxCursors {
    private var cursors: Map<String, MailboxCursor> = emptyMap()

    override suspend fun load(): Map<String, MailboxCursor> = cursors

    override suspend fun save(cursors: Map<String, MailboxCursor>) {
        this.cursors = cursors.toMap()
    }
}

/**
 * [MailboxCursors] in the preferences of a store ([PreferenceStore], under [key]): one JSON value
 * with the version of its format, 1. A value this version cannot read (written by a newer
 * application, or damaged) is never written over: the cursors are then kept in memory only, and the
 * visits read the mailboxes from their oldest record again (what was taken already is dropped as
 * applied).
 */
public class PreferenceMailboxCursors(
    private val preferences: PreferenceStore,
    private val key: String = DEFAULT_KEY
) : MailboxCursors {
    private var readOnly = false
    private var inMemory: Map<String, MailboxCursor> = emptyMap()

    @Serializable
    internal class Stored(val version: Int, val mailboxes: Map<String, MailboxCursor> = emptyMap())

    override suspend fun load(): Map<String, MailboxCursor> {
        if (readOnly) return inMemory
        val text = preferences.preference(key) ?: return emptyMap()
        val stored = decode(text)
        if (stored == null || stored.version > VERSION) {
            readOnly = true
            return inMemory
        }
        return stored.mailboxes
    }

    override suspend fun save(cursors: Map<String, MailboxCursor>) {
        if (readOnly) {
            inMemory = cursors.toMap()
            return
        }
        preferences.setPreference(key, encode(cursors))
    }

    public companion object {
        /** The preference the cursors are kept under, by default. */
        public const val DEFAULT_KEY: String = "pageboard.sync.mailboxes"

        /** The version of the format written. */
        internal const val VERSION: Int = 1

        private val json = Json { ignoreUnknownKeys = true }

        internal fun encode(cursors: Map<String, MailboxCursor>): String = json.encodeToString(Stored.serializer(), Stored(VERSION, cursors))

        internal fun decode(text: String): Stored? = try {
            json.decodeFromString(Stored.serializer(), text)
        } catch (_: SerializationException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }
}
