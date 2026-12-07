package io.github.valerioisufi.pageboard.sync

import io.github.valerioisufi.pageboard.model.change.TextData
import io.github.valerioisufi.pageboard.platform.currentTimeMillis
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Manages outgoing delta compression, incoming ink/text reassembly, and bounded per-link
 * delivery channels for ephemeral [Presence] updates (GRASP Pure Fabrication).
 */
internal class PresenceRelay(private val wholeIntervalMs: Long) {
    private class SentPresence(
        var stroke: Long = 0,
        var inputs: Int = 0,
        var text: TextData? = null,
        var selectionIds: List<String>? = null,
        var wholeAt: Long = 0
    )

    private val mutex = Mutex()
    private val lastPresences = mutableMapOf<Pair<String, String>, Pair<Presence, Any>>()
    private val sentPresences = mutableMapOf<String, SentPresence>()
    private val presenceState = MutableStateFlow<List<Presence>>(emptyList())
    private var presenceSequence = 0L

    /** Live presence list of remote peers across open documents. */
    val presences: StateFlow<List<Presence>> = presenceState.asStateFlow()

    /** Bounded per-link presence channel dropping oldest frames under backpressure. */
    fun newChannel(): Channel<PresenceMessage> = Channel(LINK_CAPACITY, BufferOverflow.DROP_OLDEST)

    suspend fun resetWhole(documentId: String) {
        mutex.withLock { sentPresences[documentId]?.wholeAt = 0L }
    }

    suspend fun detach(link: Any) {
        mutex.withLock {
            if (lastPresences.values.removeAll { it.second === link }) {
                presenceState.value = lastPresences.values.map { it.first }
            }
        }
    }

    suspend fun prepareOutgoing(
        documentId: String,
        replica: String,
        name: String,
        presence: Presence
    ): PresenceContent = mutex.withLock {
        val now = currentTimeMillis()
        presenceSequence = maxOf(presenceSequence + 1, now)
        val sent = sentPresences.getOrPut(documentId) { SentPresence() }
        val whole = now - sent.wholeAt >= wholeIntervalMs
        if (whole) sent.wholeAt = now
        val inputs = presence.inkInputs
        val from = if (!whole && presence.stroke != 0L && presence.stroke == sent.stroke && inputs >= sent.inputs) sent.inputs else 0
        val textKept = !whole && presence.text != null && presence.text == sent.text
        val selectionIds = presence.selection?.ids
        val selectionKept = !whole && selectionIds != null && selectionIds == sent.selectionIds
        sent.stroke = presence.stroke
        sent.inputs = inputs
        sent.text = presence.text
        sent.selectionIds = selectionIds
        val part = presence.copy(
            ink = presence.ink.subList(from * Presence.INK_VALUES, presence.ink.size).toList(),
            text = presence.text.takeUnless { textKept },
            selection = presence.selection?.let { if (selectionKept) it.copy(ids = emptyList()) else it },
            replica = replica,
            name = name,
            sequence = presenceSequence
        )
        PresenceContent(part, from, textKept, selectionKept)
    }

    /**
     * Reassembles [message] sent over [link] relative to the previous presence from the same
     * replica, ignoring stale sequences or [ownReplica], and returns the merged [Presence] if
     * accepted.
     */
    suspend fun recordIncoming(
        link: Any,
        message: PresenceContent,
        ownReplica: String
    ): Presence? = mutex.withLock {
        val presence = message.presence
        if (presence.replica == ownReplica) return@withLock null
        val key = presence.documentId to presence.replica
        val last = lastPresences[key]?.first
        if (last != null && last.sequence >= presence.sequence) return@withLock null
        val from = message.inkFrom * Presence.INK_VALUES
        val ink = when {
            from == 0 -> presence.ink
            last != null && last.stroke == presence.stroke && last.ink.size >= from -> last.ink.subList(0, from) + presence.ink
            last != null && last.stroke == presence.stroke -> last.ink
            else -> emptyList()
        }
        val text = if (message.textKept) last?.text else presence.text
        val selection = presence.selection?.let { if (message.selectionKept) it.copy(ids = last?.selection?.ids.orEmpty()) else it }
        val shapeDraft = presence.shapeDraft?.takeIf { it.isValid() }
        val updated = presence.copy(
            ink = ink,
            text = text,
            selection = selection,
            shapeDraft = shapeDraft,
            receivedAt = currentTimeMillis()
        )
        lastPresences[key] = updated to link
        presenceState.value = lastPresences.values.map { it.first }
        updated
    }

    companion object {
        const val LINK_CAPACITY: Int = 8
    }
}
