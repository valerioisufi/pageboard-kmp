package io.github.valerioisufi.pencilnotes

import io.github.valerioisufi.pageboard.sync.StoreIdentity
import io.github.valerioisufi.pageboard.sync.protocol.DeviceIdentity
import io.github.valerioisufi.pageboard.sync.ui.InvitationLinks
import io.github.valerioisufi.pageboard.ink.InkStrokeModeller
import io.github.valerioisufi.pageboard.session.EditorSessions
import io.github.valerioisufi.pageboard.store.OpenDocuments
import io.github.valerioisufi.pageboard.store.room.RoomDocumentStore
import io.github.valerioisufi.pageboard.store.room.db.createPageboardDatabase

/**
 * The notes of PencilNotes in this process (`docs/plans/instances.md`): the database of the platform,
 * opened once (Room must not open its file twice), its store bound to its device identity, the
 * documents being changed and the editing sessions, shared by every window and kept across the
 * activities created again (what works on them is in [PencilNotesServices]).
 */
object PencilNotesData {
    private val bound: Pair<RoomDocumentStore, DeviceIdentity> by lazy {
        val store = RoomDocumentStore(createPageboardDatabase(), InkStrokeModeller)
        store to runBlockingStore { StoreIdentity.of(store) }
    }

    /** The store of the notes, their strokes modeled as the editor draws them, bound to [identity]. */
    val store: RoomDocumentStore get() = bound.first

    /** The device identity bound to [store], kept in its own slot before any document opens. */
    val identity: DeviceIdentity get() = bound.second

    /**
     * The documents of [store] being changed (see [OpenDocuments]), on the main thread: shared by
     * the editors and the synchronization with the other devices.
     */
    val documents: OpenDocuments by lazy { OpenDocuments(store) }

    /** The editing sessions of every window: the desktop saves them before exiting. */
    val sessions: EditorSessions = EditorSessions()

    /** The invitations opened from outside (a `pageboard://join` link), given by the platforms before any window exists. */
    val invitations: InvitationLinks = InvitationLinks()
}

/** Runs [block] synchronously on startup while binding the store before documents open. */
internal expect fun <T> runBlockingStore(block: suspend () -> T): T
