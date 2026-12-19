package ru.arc.regen

import org.bukkit.block.data.BlockData

/** Only a mismatch observed before a terrain edit can opt into this recovery path. */
internal class TerrainConflict : IllegalStateException("changed_during_work")

/** A known local veto. A provider outage or an exception from the writer must still halt the pass. */
internal class LocalProtection(reason: String) : IllegalStateException(reason) {
    companion object {
        // Per-block providers also deny access on exceptions, so their vetoes are ambiguous.
        val reasons = setOf("protected_entity", "player_nearby", "block_entity", "lands_claim", "worldguard_region")
    }
}

internal fun canDeferPartial(cause: Throwable, blocker: String?, undoFailed: Boolean): Boolean =
    !undoFailed && (cause is TerrainConflict || cause is LocalProtection && cause.message in LocalProtection.reasons) &&
        blocker in LocalProtection.reasons

internal class QueueRollback(private val conflict: TerrainConflict) {
    var original = 0
        private set
    var changed = 0
        private set

    /** True means a write was performed and confirmed. No other state may be overwritten. */
    fun undo(change: Change<BlockData>, read: () -> BlockData, restore: () -> Unit): Boolean {
        val current = read()
        when {
            current.sameState(change.before) -> original++
            current.sameState(change.after) -> {
                restore()
                check(read().sameState(change.before)) { "rollback_write_failed" }
                return true
            }
            else -> changed++
        }
        return false
    }

    fun canSkip(failure: Throwable, written: Int, reverted: Int, finished: Boolean, blocked: Boolean): Boolean =
        failure === conflict && finished && !blocked && written == reverted + original + changed
}
