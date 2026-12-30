package ru.arc.regen

import org.bukkit.block.data.BlockData
import java.util.concurrent.CancellationException
import java.util.concurrent.RejectedExecutionException

/** Only wrap snapshot reads, pure comparison or a write with its own verified compensation. */
internal class ChunkDataFailure(val operation: String, cause: RuntimeException) : RuntimeException(cause.message, cause)

internal inline fun <T> chunkData(operation: String, readOrRepair: () -> T): T = try {
    readOrRepair()
} catch (failure: RuntimeException) {
    // Unknown wrapped failures can include an API error or a failed repair. Never
    // turn those, a stopped executor or a cancellation into permission to advance.
    if (failure.cause != null || failure.suppressed.isNotEmpty() || failure is CancellationException ||
        failure is RejectedExecutionException || failure is SecurityException) throw failure
    throw ChunkDataFailure(operation, failure)
}

internal fun canDeferDataFailure(
    failure: ChunkDataFailure, stopped: Throwable?, written: Int, reverted: Int,
    undoFinished: Boolean, blocked: Boolean,
): Boolean = !blocked && undoFinished && written == reverted && (written == 0 || failure === stopped)

/** Only a mismatch observed before a terrain edit can opt into this recovery path. */
internal class TerrainConflict : IllegalStateException("changed_during_work")

// A moving fluid can invalidate an otherwise valid snapshot. Once compensation is
// complete, keep this chunk in the retry mask instead of losing it from a full pass.
internal fun retryAfterSkip(claimsOnly: Boolean, reason: String?) = claimsOnly && when (reason) {
    "changed_during_work", "activity", "container_viewed", "chunk_unavailable", "reference_unavailable" -> true
    else -> false
}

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
