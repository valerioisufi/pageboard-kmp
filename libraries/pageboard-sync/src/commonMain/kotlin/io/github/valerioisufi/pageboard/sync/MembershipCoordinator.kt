package io.github.valerioisufi.pageboard.sync

import io.github.valerioisufi.pageboard.sync.protocol.Permission
import io.github.valerioisufi.pageboard.sync.protocol.Role

/**
 * Coordinates permission checks and ordered MLS commit replay for a shared access (GRASP Pure
 * Fabrication extracted from [SyncEngine]).
 */
internal object MembershipCoordinator {
    /** Whether [role] holds [permission]. */
    fun allows(role: Role?, permission: Permission): Boolean = role?.let { permission in it.permissions } == true

    /**
     * Ordered list of `(fromEpoch, SavedCommit)` stored in [state] starting at [fromEpoch] up to
     * `state.epoch - 1`, stopping at the first gap if any commit is missing.
     */
    fun commitsFrom(state: SharingState, fromEpoch: Int): List<Pair<Int, SavedCommit>> {
        if (fromEpoch <= 0 || fromEpoch >= state.epoch) return emptyList()
        val result = mutableListOf<Pair<Int, SavedCommit>>()
        for (epoch in fromEpoch until state.epoch) {
            val saved = state.commits[epoch] ?: break
            result += epoch to saved
        }
        return result
    }
}
