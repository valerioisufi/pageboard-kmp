package io.github.valerioisufi.pageboard.sync.ui

import io.github.valerioisufi.pageboard.sync.protocol.ExperimentalSyncApi

/** Outcome of a single silent-push or background mailbox wakeup pass ([Collaboration.syncMailboxNow]). */
@ExperimentalSyncApi
public enum class WakeupOutcome {
    /** New records were pulled and applied during the wakeup visit. */
    NEW_DATA,
    /** The mailbox store was reached cleanly with no pending records to apply. */
    NO_DATA,
    /** No store is configured/enabled, the visit failed, or it timed out. */
    FAILED
}
