package ru.arc.regen

import me.angeschossen.lands.api.events.ChunkDeleteEvent
import org.bukkit.Bukkit
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.plugin.java.JavaPlugin
import ru.arc.core.LifecycleTaskScope
import java.util.UUID

/** Lands emits one hint per chunk, including bulk releases and land deletion. */
class LandsUnclaimListener(
    private val scope: LifecycleTaskScope,
    private val record: (UUID, Int, Int) -> Unit,
) : Listener {
    private class Hint(val event: ChunkDeleteEvent, var attempts: Int = 0)

    private val provider = requireNotNull(Bukkit.getPluginManager().getPlugin("Lands"))
    private val claims = LandsClaims(JavaPlugin.getProvidingPlugin(LandsUnclaimListener::class.java))
    private val pending = LinkedHashMap<ChunkId, Hint>()
    private var scheduled = false

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onUnclaim(event: ChunkDeleteEvent) {
        if (!Bukkit.isPrimaryThread()) return
        val key = ChunkId(event.world.uid, event.x, event.z)
        if (key in pending || pending.size < MAX_PENDING) pending[key] = Hint(event)
        schedule()
    }

    fun cancelHint(id: ChunkId) {
        pending.remove(id)
    }

    private fun schedule() {
        if (scheduled || pending.isEmpty()) return
        scheduled = scope.runLater(RECHECK_TICKS) { recheck() } != null
    }

    private fun recheck() {
        scheduled = false
        try {
            if (!provider.isEnabled || Bukkit.getPluginManager().getPlugin("Lands") !== provider) {
                pending.clear()
                return
            }
            val started = System.nanoTime()
            repeat(minOf(pending.size, PER_PASS)) {
                if (System.nanoTime() - started >= PASS_NANOS) return
                val iterator = pending.entries.iterator()
                val (key, hint) = iterator.next()
                iterator.remove()
                if (hint.event.isCancelled) return@repeat
                val world = Bukkit.getWorld(key.world) ?: return@repeat
                val claimed = protectionRead<Boolean?>(null) { claims.isClaimed(world, key.x, key.z) }
                if (claimed == false) {
                    record(key.world, key.x, key.z)
                } else if (++hint.attempts < MAX_PASSES) {
                    pending.putIfAbsent(key, hint)
                }
            }
        } finally {
            schedule()
        }
    }

    private companion object {
        const val MAX_PENDING = 4096
        const val PER_PASS = 32
        const val PASS_NANOS = 1_000_000L
        const val RECHECK_TICKS = 5L
        const val MAX_PASSES = 16
    }
}
