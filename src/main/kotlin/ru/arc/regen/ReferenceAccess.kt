package ru.arc.regen

import net.kyori.adventure.text.Component
import org.bukkit.Location
import org.bukkit.World
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.player.PlayerChangedWorldEvent
import org.bukkit.event.player.PlayerJoinEvent
import org.bukkit.event.player.PlayerPortalEvent
import org.bukkit.event.player.PlayerRespawnEvent
import org.bukkit.event.world.SpawnChangeEvent
import org.bukkit.event.world.WorldLoadEvent
import org.bukkit.event.world.WorldUnloadEvent
import org.bukkit.event.player.PlayerTeleportEvent
import org.bukkit.plugin.java.JavaPlugin
import com.destroystokyo.paper.event.player.PlayerSetSpawnEvent
import io.papermc.paper.event.player.AsyncPlayerSpawnLocationEvent

/** Guard the configured slots before a world is created or its receipt is read. */
internal class ReferenceAccess(private val plugin: JavaPlugin, settings: RegenSettings) : Listener {
    private val rules = settings.rules
    @Volatile private var routes = routes()

    private fun policy(world: World?) = world?.let {
        rules.firstOrNull { rule ->
            it.matchesWorld(rule.reference) || (it.key.namespace == "minecraft" && it.key.key == rule.reference)
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    fun teleport(event: PlayerTeleportEvent) {
        if (policy(event.to.world) != null) event.isCancelled = true
    }

    // Bukkit dispatches portal events on a separate handler list.
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    fun portal(event: PlayerPortalEvent) = teleport(event)

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    fun setSpawn(event: PlayerSetSpawnEvent) {
        if (policy(event.location?.world) != null) event.isCancelled = true
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    fun respawn(event: PlayerRespawnEvent) {
        redirect(event.player, event.respawnLocation) { event.respawnLocation = it }
    }

    // Build destinations on Main. The async login callback only reads a published snapshot.
    private fun routes(except: World? = null): List<Pair<World, Location>> {
        val worlds = plugin.server.worlds.filterNot { it === except }
        return worlds.mapNotNull { source ->
            val rule = policy(source) ?: return@mapNotNull null
            val target = worlds.singleOrNull { it.matchesWorld(rule.target) && policy(it) == null }
            target?.let { source to it.spawnLocation.clone() }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    fun loaded(event: WorldLoadEvent) { routes = routes() }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun unloaded(event: WorldUnloadEvent) { routes = routes(event.world) }

    @EventHandler(priority = EventPriority.MONITOR)
    fun spawnMoved(event: SpawnChangeEvent) { routes = routes() }

    @EventHandler(priority = EventPriority.HIGHEST)
    fun login(event: AsyncPlayerSpawnLocationEvent) {
        destination(event.spawnLocation)?.let { event.spawnLocation = it }
    }

    internal fun destination(location: Location): Location? =
        routes.firstOrNull { it.first === location.world }?.second?.clone()

    private fun redirect(player: Player, original: Location, move: (Location) -> Unit) {
        if (policy(original.world) == null) return
        val safe = destination(original)
        if (safe == null) player.kick(denied) else move(safe)
    }

    // A later hook can still override the destination, including when restoring saved player data.
    @EventHandler(priority = EventPriority.HIGHEST)
    fun join(event: PlayerJoinEvent) = guard(event.player)

    @EventHandler(priority = EventPriority.HIGHEST)
    fun changed(event: PlayerChangedWorldEvent) = guard(event.player)

    private fun guard(player: Player) {
        if (policy(player.world) != null) player.kick(denied)
    }

    private val denied = Component.text("В этот мир вход закрыт.")
}
