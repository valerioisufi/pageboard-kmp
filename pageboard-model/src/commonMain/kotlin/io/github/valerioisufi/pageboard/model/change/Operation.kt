package io.github.valerioisufi.pageboard.model.change

import io.github.valerioisufi.pageboard.model.Stamp
import io.github.valerioisufi.pageboard.platform.currentTimeMillis
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * The hybrid logical clock of a [replica]: its stamps follow the wall clock and are greater
 * than every stamp it has seen ([observe]), even when the clocks of the devices differ.
 */
public class HybridClock(public val replica: String, private val wallClock: () -> Long = ::currentTimeMillis) {
    private var last = Stamp.ZERO

    /** A new stamp, greater than every stamp made or seen before. */
    public fun next(): Stamp {
        val now = wallClock()
        last = when {
            now > last.time -> Stamp(now, 0, replica)
            last.counter < Int.MAX_VALUE -> Stamp(last.time, last.counter + 1, replica)
            // The counter at its greatest (a stamp seen with it): the next millisecond, rather
            // than a negative counter (a smaller stamp)
            else -> Stamp(last.time + 1, 0, replica)
        }
        return last
    }

    /** Takes into account a stamp made elsewhere: the next stamps are greater. */
    public fun observe(stamp: Stamp) {
        if (stamp.time > last.time || (stamp.time == last.time && stamp.counter > last.counter)) {
            last = Stamp(stamp.time, stamp.counter, replica)
        }
    }

    /**
     * Whether [stamp], made elsewhere, may be observed: at most [MAX_AHEAD_MS] ahead of the wall
     * clock here, and with no negative part. A stamp further ahead (of a clock set wrong, or of a
     * member stamping its changes as it likes) would push this clock with it, and its change would
     * win over the ones made after it.
     */
    public fun admits(stamp: Stamp): Boolean =
        stamp.time >= 0 && stamp.counter >= 0 && stamp.time <= wallClock() + MAX_AHEAD_MS

    public companion object {
        /**
         * How far ahead of the wall clock here a stamp made elsewhere may be (see [admits]): an
         * hour, far more than the clocks set by the network ever differ.
         */
        public const val MAX_AHEAD_MS: Long = 60 * 60 * 1000L
    }
}

/** A change as made by [replica]: its [sequence] number among the changes of that replica. */
@Serializable
public data class OperationId(val replica: String, val sequence: Long)

/**
 * Who wrote a change when it is not the user of the device that made it (see [Operation.author]).
 * Sealed and exchanged between the devices: a new kind is a change of the protocol of the
 * synchronization (`docs/plans/protocol-6.md`).
 */
@Serializable
public sealed interface ChangeAuthor {
    /** Whether it is well formed (what another device sends is checked). */
    public fun isValid(): Boolean

    /** A model outside of the application (e.g. an assistant), named [name] as it gave its name; accepted by the user. */
    @Serializable
    @SerialName("model")
    public data class Model(val name: String) : ChangeAuthor {
        override fun isValid(): Boolean = name.isNotBlank() && name.length <= MAX_NAME_LENGTH
    }

    public companion object {
        /** The longest name of an author. */
        public const val MAX_NAME_LENGTH: Int = 64
    }
}

/**
 * A change of a document as it is logged and exchanged: who made it ([id], the device of its
 * replica), when, the change, and who wrote it when it is not the user of that device ([author]:
 * signed with the operation, so that a member cannot mark the change of another).
 */
@Serializable
public data class Operation(val id: OperationId, val stamp: Stamp, val change: DocumentChange, val author: ChangeAuthor? = null)
