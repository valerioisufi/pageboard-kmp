package io.github.valerioisufi.pageboard.sync

/**
 * What the store of the changes kept for the devices offline does for a document or a shared
 * folder, as the last visits found it (see [SyncEngine.mailboxOf] and
 * `docs/plans/store-and-forward-relay.md`, "What the user sees").
 */
public class MailboxStatus internal constructor(
    /** The document or the shared folder. */
    public val itemId: String,
    /** The member devices not connected the changes of this device were left for, at the last visit. */
    public val leftFor: Set<String>,
    /** This device learned of a new epoch from the store, and waits for a member to give its commit (`MlsCommit`). */
    public val newKeyMissing: Boolean,
    /** Records were dropped by the store before this device read them (older than its retention): they come from another device when it is online. */
    public val missed: Boolean,
    /** The store refused what this device left (a mailbox full): the changes wait for the devices to meet, or a later visit. */
    public val full: Boolean,
    /** The records refused since the engine started: not opening, not understood, or not checking. */
    public val refused: Int,
    /** The changes of other devices taken from the store since the engine started. */
    public val taken: Int,
    /** When the last visit ended (milliseconds since the epoch), `0` for none. */
    public val visitedAt: Long
) {
    override fun toString(): String =
        "MailboxStatus($itemId, leftFor=${leftFor.size}, newKeyMissing=$newKeyMissing, missed=$missed, full=$full, refused=$refused, taken=$taken)"
}

/**
 * What a visit to the store did (see [SyncEngine.visit]): the mailboxes read, the records read,
 * left and refused, the entries taken and the ones waiting at its end, the members not connected.
 */
public class MailboxVisit internal constructor(
    public val mailboxes: Int,
    public val read: Int,
    public val left: Int,
    public val refused: Int,
    public val taken: Int,
    public val waiting: Int,
    /** The member devices of the accesses not connected to this one at the end of the visit (each once). */
    public val offline: Int
) {
    override fun toString(): String = "MailboxVisit(mailboxes=$mailboxes, read=$read, left=$left, refused=$refused, taken=$taken, waiting=$waiting, offline=$offline)"
}
