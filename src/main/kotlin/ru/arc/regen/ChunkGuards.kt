package ru.arc.regen

import com.sk89q.worldedit.bukkit.BukkitAdapter
import com.sk89q.worldedit.math.BlockVector3
import com.sk89q.worldguard.WorldGuard
import com.sk89q.worldguard.protection.regions.ProtectedCuboidRegion
import com.sk89q.worldguard.protection.regions.RegionQuery
import me.angeschossen.lands.api.LandsIntegration
import org.bukkit.Bukkit
import org.bukkit.Chunk
import org.bukkit.Material
import org.bukkit.World
import org.bukkit.entity.AbstractVillager
import org.bukkit.entity.ArmorStand
import org.bukkit.entity.Display
import org.bukkit.entity.Entity
import org.bukkit.entity.Hanging
import org.bukkit.entity.Interaction
import org.bukkit.entity.Tameable
import org.bukkit.entity.Vehicle
import org.bukkit.plugin.Plugin
import org.bukkit.plugin.java.JavaPlugin
import ru.arc.paper.protection.PaperBlockProtection
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

class ChunkGuards(plugin: JavaPlugin) {
    private val lands = OptionalClaimGuard(plugin, "Lands", "me.angeschossen.lands.api.LandsIntegration", "lands_unavailable") {
        LandsClaims(plugin)
    }
    private val worldGuard = OptionalClaimGuard(plugin, "WorldGuard", "com.sk89q.worldguard.WorldGuard", "worldguard_unavailable") {
        WorldGuardClaims()
    }

    fun rejection(chunk: Chunk, playerRadius: Int, claimRadius: Int): String? {
        if (!Bukkit.isPrimaryThread()) return "off_thread"
        return protectionRead("chunk_unavailable") {
            if (!chunk.isLoaded || !chunk.isEntitiesLoaded) return "chunk_unavailable"
            val world = chunk.world
            val x = chunk.x
            val z = chunk.z
            if (world.players.any { player ->
                    val location = player.location
                    abs((location.blockX shr 4).toLong() - x) <= playerRadius &&
                        abs((location.blockZ shr 4).toLong() - z) <= playerRadius
                }
            ) return "player_nearby"
            lands.rejection(world, x, z, claimRadius)?.let { return it }
            worldGuard.rejection(world, x, z, 0)?.let { return it }
            if (hasProtectedTiles(chunk)) return "block_entity"
            if (chunk.entities.any(::protectedEntity)) return "protected_entity"
            null
        }
    }

    fun isProtected(world: World, x: Int, y: Int, z: Int): Boolean =
        !Bukkit.isPrimaryThread() || PaperBlockProtection.isProtected(world.uid, x, y, z)

    private fun protectedEntity(entity: Entity): Boolean =
        entity is Hanging || entity is ArmorStand || entity is Display || entity is Interaction ||
            entity is Vehicle || entity is AbstractVillager || (entity is Tameable && entity.isTamed) ||
            entity.customName() != null
}

// Overworld 4022 places sensors throughout deep caves. Identical sculk is left completely alone.
internal fun naturalSculk(type: Material) =
    type == Material.SCULK_SENSOR || type == Material.SCULK_CATALYST || type == Material.SCULK_SHRIEKER

internal fun hasProtectedTiles(chunk: Chunk) = chunk.getTileEntities(false).any { !naturalSculk(it.type) }

internal interface ClaimGuard {
    fun rejection(world: World, x: Int, z: Int, radius: Int): String?
}

private class OptionalClaimGuard(
    private val plugin: Plugin,
    private val name: String,
    private val apiClass: String,
    private val unavailable: String,
    private val create: () -> ClaimGuard,
) {
    private var provider: Plugin? = null
    private var guard: ClaimGuard? = null

    fun rejection(world: World, x: Int, z: Int, radius: Int): String? {
        return protectionRead(unavailable) {
            val active = plugin.server.pluginManager.getPlugin(name)
            if (active == null || !active.isEnabled) {
                provider = null
                guard = null
                return if (active == null) null else unavailable
            }
            if (provider !== active) {
                provider = active
                guard = null
                Class.forName(apiClass, false, active.javaClass.classLoader)
                guard = create()
            }
            val bound = guard ?: return unavailable
            bound.rejection(world, x, z, radius)
        }
    }
}

internal class LandsClaims(plugin: Plugin) : ClaimGuard {
    private val lands = LandsIntegration.of(plugin)
    private val ready = AtomicBoolean()

    init {
        lands.onLoad { ready.set(true) }
    }

    fun isClaimed(world: World, x: Int, z: Int): Boolean? {
        if (!ready.get()) return null
        val landWorld = lands.getWorld(world) ?: return null
        return landWorld.getLandByUnloadedChunk(x, z) != null
    }

    override fun rejection(world: World, x: Int, z: Int, radius: Int): String? {
        if (!ready.get()) return "lands_unavailable"
        val landWorld = lands.getWorld(world) ?: return null
        for (dx in -radius..radius) {
            for (dz in -radius..radius) {
                if (landWorld.getLandByUnloadedChunk(x + dx, z + dz) != null) return "lands_claim"
            }
        }
        return null
    }
}

private class WorldGuardClaims : ClaimGuard {
    override fun rejection(world: World, x: Int, z: Int, radius: Int): String? {
        val regions = WorldGuard.getInstance().platform.regionContainer.get(BukkitAdapter.adapt(world))
            ?: return "worldguard_unavailable"
        val minX = x shl 4
        val minZ = z shl 4
        val volume = ProtectedCuboidRegion(
            "arcregen_query",
            BlockVector3.at(minX, world.minHeight, minZ),
            BlockVector3.at(minX + 15, world.maxHeight - 1, minZ + 15),
        )
        return if (regions.getApplicableRegions(volume, RegionQuery.QueryOption.NONE).size() > 0) "worldguard_region" else null
    }
}

internal inline fun <T> protectionRead(unavailable: T, read: () -> T): T = try {
    read()
} catch (_: Exception) {
    unavailable
} catch (_: LinkageError) {
    unavailable
}
