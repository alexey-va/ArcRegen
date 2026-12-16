package ru.arc.regen

/** One sample per poll. Missed starts never build up credit for a burst. */
internal class QueuePace(private val base: Long, private val adaptive: Boolean) {
    val pollTicks = if (adaptive) 5L else base
    var multiplier = 1
        private set
    private var healthyTicks = 0L
    private var elapsed = 0L

    fun reset() {
        multiplier = 1
        healthyTicks = 0
        elapsed = 0
    }

    fun allow(mspt: Double, tps: Double, available: Boolean): Boolean {
        if (mspt !in 0.0..40.0 || !tps.isFinite() || tps < 19.0) {
            reset()
            multiplier = 0
            return false
        }
        val limit = when {
            !adaptive || mspt > 30 || tps < 19.5 -> 1
            mspt > 20 || tps < 19.8 -> 2
            else -> 4
        }
        // Back off immediately. Recover only one step per ten seconds of sustained headroom.
        if (multiplier == 0) multiplier = 1
        if (limit <= multiplier) {
            multiplier = limit
            healthyTicks = 0
        } else {
            healthyTicks += pollTicks
            if (healthyTicks >= 200) {
                multiplier *= 2
                healthyTicks = 0
            }
        }
        elapsed = minOf(elapsed + pollTicks, base)
        if (!available || elapsed * multiplier < base) return false
        elapsed = 0
        return true
    }
}
