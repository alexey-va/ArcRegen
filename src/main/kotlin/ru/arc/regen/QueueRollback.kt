package ru.arc.regen

/** Only a mismatch observed before a terrain edit can opt into this recovery path. */
internal class TerrainConflict : IllegalStateException("changed_during_work")

internal class QueueRollback(private val conflict: TerrainConflict) {
    var original = 0
        private set
    var changed = 0
        private set

    /** True means a write was performed and confirmed. No other state may be overwritten. */
    fun <T> undo(change: Change<T>, read: () -> T, restore: () -> Unit): Boolean {
        when (read()) {
            change.before -> original++
            change.after -> {
                restore()
                check(read() == change.before) { "rollback_write_failed" }
                return true
            }
            else -> changed++
        }
        return false
    }

    fun canSkip(failure: Throwable, written: Int, reverted: Int, finished: Boolean, blocked: Boolean): Boolean =
        failure === conflict && finished && !blocked && written == reverted + original + changed
}
