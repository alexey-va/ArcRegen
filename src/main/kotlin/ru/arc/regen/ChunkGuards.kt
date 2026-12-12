package ru.arc.regen

import com.sk89q.worldedit.bukkit.BukkitAdapter
import com.sk89q.worldedit.math.BlockVector3
import com.sk89q.worldguard.WorldGuard
import com.sk89q.worldguard.protection.regions.ProtectedCuboidRegion
import com.sk89q.worldguard.protection.regions.RegionQuery
import me.angeschossen.lands.api.LandsIntegration
import me.angeschossen.lands.api.land.LandWorld
import org.bukkit.Bukkit
import org.bukkit.Chunk
import org.bukkit.Material
import org.bukkit.World
import org.bukkit.block.Container
import org.bukkit.entity.AbstractVillager
import org.bukkit.entity.ArmorStand
import org.bukkit.entity.Display
import org.bukkit.entity.Entity
import org.bukkit.entity.Hanging
import org.bukkit.entity.Interaction
import org.bukkit.entity.Tameable
import org.bukkit.entity.Vehicle
import org.bukkit.event.block.BlockBreakEvent
import org.bukkit.event.block.BlockPlaceEvent
import org.bukkit.plugin.Plugin
import org.bukkit.plugin.java.JavaPlugin
import ru.arc.paper.protection.PaperBlockProtection
import java.lang.invoke.MethodHandles
import java.lang.invoke.MethodType
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

class ChunkGuards(plugin: JavaPlugin) {
    private val lands = OptionalClaimGuard(plugin, "Lands", "me.angeschossen.lands.api.LandsIntegration", "lands_unavailable") { provider ->
        LandsClaims(plugin, provider)
    }
    private val worldGuard = OptionalClaimGuard(plugin, "WorldGuard", "com.sk89q.worldguard.WorldGuard", "worldguard_unavailable") {
        WorldGuardClaims()
    }

    fun claimRejection(
        world: World, x: Int, z: Int, claimRadius: Int, requireLands: Boolean = false, requireWorldGuard: Boolean = false,
    ): String? {
        if (!Bukkit.isPrimaryThread()) return "off_thread"
        if (claimRadius !in 0..8) return "invalid_claim_radius"
        return lands.rejection(world, x, z, claimRadius, requireLands)
            ?: worldGuard.rejection(world, x, z, 0, requireWorldGuard)
    }

    fun rejection(
        chunk: Chunk, playerRadius: Int, claimRadius: Int, requireLands: Boolean = false, requireWorldGuard: Boolean = false,
        allowContainers: Boolean = false,
    ): String? {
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
            claimRejection(world, x, z, claimRadius, requireLands, requireWorldGuard)?.let { return it }
            if (hasProtectedTiles(chunk, allowContainers)) return "block_entity"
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

internal fun hasProtectedTiles(chunk: Chunk, allowContainers: Boolean = false) = chunk.getTileEntities(false).any {
    !naturalSculk(it.type) && !(allowContainers && it is Container && ContainerEdits.isContainer(it.type))
}

internal interface ClaimGuard {
    fun rejection(world: World, x: Int, z: Int, radius: Int, required: Boolean): String?
}

private class OptionalClaimGuard(
    private val plugin: Plugin,
    private val name: String,
    private val apiClass: String,
    private val unavailable: String,
    private val create: (Plugin) -> ClaimGuard,
) {
    private var seen = false
    private var provider: Plugin? = null
    private var guard: ClaimGuard? = null

    fun rejection(world: World, x: Int, z: Int, radius: Int, required: Boolean): String? {
        return protectionRead(unavailable) {
            val active = plugin.server.pluginManager.getPlugin(name)
            if (active != null) seen = true
            if (active == null || !active.isEnabled) {
                provider = null
                guard = null
                return if (required || seen) unavailable else null
            }
            if (provider !== active) {
                provider = active
                guard = null
                Class.forName(apiClass, false, active.javaClass.classLoader)
                guard = create(active)
            }
            val bound = guard ?: return unavailable
            bound.rejection(world, x, z, radius, required)
        }
    }
}

internal interface LandsClaimHealth {
    fun readable(world: LandWorld): Boolean
    fun locked(world: LandWorld, x: Int, z: Int): Boolean
}

internal class LandsClaims(
    private val lands: LandsIntegration,
    private val provider: Plugin,
    private val health: LandsClaimHealth?,
) : ClaimGuard {
    constructor(plugin: Plugin, provider: Plugin = requireNotNull(plugin.server.pluginManager.getPlugin("Lands"))) :
        this(LandsIntegration.of(plugin), provider, if (provider.pluginMeta.version == "8.9.6") Lands896Health(provider) else null)

    private val ready = AtomicBoolean()

    init {
        lands.onLoad { ready.set(true) }
    }

    fun isClaimed(world: World, x: Int, z: Int): Boolean? {
        if (!available(required = false)) return null
        val landWorld = lands.getWorld(world) ?: return null
        if (!readable(world, landWorld) || health?.locked(landWorld, x, z) == true) return null
        return landWorld.getLandByUnloadedChunk(x, z) != null
    }

    override fun rejection(world: World, x: Int, z: Int, radius: Int, required: Boolean): String? {
        if (!available(required)) return "lands_unavailable"
        val landWorld = lands.getWorld(world) ?: return if (required) "lands_unavailable" else null
        if (!readable(world, landWorld)) return "lands_unavailable"
        for (dx in -radius..radius) {
            for (dz in -radius..radius) {
                val chunkX = x + dx
                val chunkZ = z + dz
                if (health?.locked(landWorld, chunkX, chunkZ) == true) return "lands_unavailable"
                if (landWorld.getLandByUnloadedChunk(chunkX, chunkZ) != null) return "lands_claim"
            }
        }
        return null
    }

    // Lands 8.9.6 calls onLoad once the singleton exists. The normal block listeners
    // come later, after its synchronous startup data load.
    private fun available(required: Boolean): Boolean = ready.get() && provider.isEnabled &&
        (!required || health != null) &&
        BlockBreakEvent.getHandlerList().registeredListeners.any { it.plugin === provider } &&
        BlockPlaceEvent.getHandlerList().registeredListeners.any { it.plugin === provider }

    private fun readable(world: World, landWorld: LandWorld): Boolean =
        landWorld.world === world && health?.readable(landWorld) != false
}

/**
 * Lands 8.9.6 can hold a registered world whose claim data failed to load.
 * The typed API also reports locked chunks as unclaimed. The exact runtime
 * getters expose Lands' own global failure, world failure and chunk lock states.
 * Required mode permits only the reviewed version until its successor is verified.
 */
private class Lands896Health(private val provider: Plugin) : LandsClaimHealth {
    private val lookup = MethodHandles.publicLookup()
    private val pluginType = vendorClass("me.angeschossen.lands.Lands").also { check(it === provider.javaClass) }
    private val dataType = vendorClass("me.angeschossen.lands.Dgduf.RLHXh")
    private val worldType = vendorClass("me.angeschossen.lands.Dgduf.RLHXh.ztTjN.UhzX.ztTjN")
    private val getData = getter(pluginType, "igzHW", dataType)
    private val loadFailed = getter(dataType, "wybtH", Boolean::class.java)
    private val worldFailed = getter(worldType, "JHesM", Boolean::class.java)
    private val chunkLocked = getter(worldType, "HXvGq", Boolean::class.java, Int::class.java, Int::class.java)

    override fun readable(world: LandWorld): Boolean =
        worldType.isInstance(world) && loadFailed.invoke(getData.invoke(provider)) == false &&
            worldFailed.invoke(world) == false

    override fun locked(world: LandWorld, x: Int, z: Int): Boolean = chunkLocked.invoke(world, x, z) != false

    private fun vendorClass(name: String): Class<*> = Class.forName(name, false, provider.javaClass.classLoader)

    private fun getter(owner: Class<*>, name: String, result: Class<*>, vararg parameters: Class<*>) =
        lookup.findVirtual(owner, name, MethodType.methodType(result, parameters.toList())).also {
            check(lookup.revealDirect(it).declaringClass === owner)
        }
}

private class WorldGuardClaims : ClaimGuard {
    override fun rejection(world: World, x: Int, z: Int, radius: Int, required: Boolean): String? {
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
