package ru.arc.regen

/** Captured once per admitted chunk, including all of its writes and any compensation. */
internal data class QueueSpeed(val interval: Long, val adaptive: Boolean, val tickNanos: Long, val prefetch: Int) {
    fun description() = "интервал=$interval т., режим=" + (if (adaptive) "адаптивный" else "фиксированный") +
        ", бюджет=${tickNanos / 1_000_000} мс, предзагрузка=$prefetch"
}

/** One sample per poll. Missed starts never build up credit for a burst. */
internal class QueuePace(private val base: Long, private val adaptive: Boolean) {
    val pollTicks = if (adaptive) 1L else base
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
        val limit = when {
            !mspt.isFinite() || mspt < 0 || !tps.isFinite() -> 0
            !adaptive -> if (mspt > 40 || tps < 19) 0 else 1
            mspt > 65 || tps < 15 -> 0
            mspt > 60 || tps < 16 -> 1
            mspt > 55 || tps < 17 -> 4
            mspt > 50 || tps < 18 -> 8
            mspt > 43 || tps < 19 -> 20
            else -> 40
        }
        if (limit == 0) {
            reset()
            multiplier = 0
            return false
        }
        // Back off immediately. Raise one step only after five seconds at 20 TPS.
        if (multiplier == 0) multiplier = 1
        if (limit <= multiplier) {
            multiplier = limit
            healthyTicks = 0
        } else if (++healthyTicks >= 100) {
            multiplier = if (multiplier == 8) 20 else multiplier * 2
            healthyTicks = 0
        }
        elapsed = minOf(elapsed + pollTicks, base)
        if (!available || elapsed * multiplier < base) return false
        elapsed = 0
        return true
    }
}
