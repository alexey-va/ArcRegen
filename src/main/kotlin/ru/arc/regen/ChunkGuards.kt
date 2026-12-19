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
import org.bukkit.Server
import org.bukkit.World
import org.bukkit.block.Container
import org.bukkit.block.Sign
import org.bukkit.entity.AbstractVillager
import org.bukkit.entity.ArmorStand
import org.bukkit.entity.Display
import org.bukkit.entity.Entity
import org.bukkit.entity.EntityType
import org.bukkit.entity.Hanging
import org.bukkit.entity.Interaction
import org.bukkit.entity.Tameable
import org.bukkit.entity.Vehicle
import org.bukkit.event.block.BlockBreakEvent
import org.bukkit.event.block.BlockPlaceEvent
import org.bukkit.plugin.Plugin
import org.bukkit.plugin.java.JavaPlugin
import ru.arc.paper.api.ArcBlockProtectionService
import ru.arc.paper.protection.PaperBlockProtection
import java.lang.invoke.MethodHandles
import java.lang.invoke.MethodType
import java.security.MessageDigest
import java.util.HexFormat
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

data class ClaimStatus(
    val rejection: String? = null,
    val lands: Boolean = false,
    val worldGuard: Boolean = false,
    val fingerprint: String = "",
) {
    val claimed get() = lands || worldGuard

    internal fun blockingReason(allowedClaims: ClaimStatus? = null): String? {
        rejection?.let { return it }
        if (allowedClaims != null) return if (this == allowedClaims) null else "claims_changed"
        return when {
            lands -> "lands_claim"
            worldGuard -> "worldguard_region"
            else -> null
        }
    }
}

class ChunkGuards internal constructor(private val lands: ClaimGuard, private val worldGuard: ClaimGuard) {
    constructor(plugin: JavaPlugin) : this(
        OptionalClaimGuard(plugin, "Lands", "me.angeschossen.lands.api.LandsIntegration", "lands_unavailable") { provider ->
            LandsClaims(plugin, provider)
        },
        OptionalClaimGuard(plugin, "WorldGuard", "com.sk89q.worldguard.WorldGuard", "worldguard_unavailable") {
            WorldGuardClaims()
        },
    )

    fun claimRejection(
        world: World, x: Int, z: Int, claimRadius: Int, requireLands: Boolean = false, requireWorldGuard: Boolean = false,
        bufferRegions: Boolean = false,
    ): String? = readClaims(world, x, z, claimRadius, requireLands, requireWorldGuard, false, bufferRegions).blockingReason()

    fun claimStatus(
        world: World, x: Int, z: Int, claimRadius: Int, requireLands: Boolean, requireWorldGuard: Boolean,
    ): ClaimStatus = readClaims(world, x, z, claimRadius, requireLands, requireWorldGuard, withFingerprint = true)

    private fun removable(sign: Sign) = SignEdits.removable(sign) &&
        !protectionRead(true) { lands.serviceSign(sign) } &&
        !isProtected(sign.world, sign.x, sign.y, sign.z)

    fun preserved(chunk: Chunk, allowContainers: Boolean): Set<Int> {
        val fixed = preservedTiles(chunk, allowContainers, ::removable).toMutableSet()
        val world = chunk.world
        // A shop sign may be attached to a chest just across the edge. Never pull an
        // unloaded neighbour into memory to check this. Keep its potential storage instead.
        fun edge(dx: Int, dz: Int) {
            val x = chunk.x + dx
            val z = chunk.z + dz
            if (!world.isChunkLoaded(x, z)) {
                if (allowContainers) for (state in chunk.getTileEntities(false)) {
                    if (state is Container && ((state.x + dx) shr 4) == x && ((state.z + dz) shr 4) == z)
                        fixed.add(tileKey(state.x, state.y, state.z))
                }
                return
            }
            val adjacent = world.getChunkAt(x, z, false)
            for (state in adjacent.getTileEntities({ block ->
                ((block.x - dx) shr 4) == chunk.x && ((block.z - dz) shr 4) == chunk.z && SignEdits.isSign(block.type)
            }, false)) {
                if (state is Sign && !removable(state)) fixed.addAll(SignEdits.supportKeys(state, chunk.x, chunk.z))
            }
        }
        edge(-1, 0)
        edge(1, 0)
        edge(0, -1)
        edge(0, 1)
        return fixed
    }

    private fun readClaims(
        world: World, x: Int, z: Int, claimRadius: Int, requireLands: Boolean, requireWorldGuard: Boolean,
        withFingerprint: Boolean, bufferRegions: Boolean = false,
    ): ClaimStatus {
        if (!Bukkit.isPrimaryThread()) return ClaimStatus(rejection = "off_thread")
        if (claimRadius !in 0..8) return ClaimStatus(rejection = "invalid_claim_radius")
        val land = lands.status(world, x, z, claimRadius, requireLands, withFingerprint)
        if (!withFingerprint && (land.rejection != null || land.claimed)) return land
        val regions = worldGuard.status(world, x, z, if (bufferRegions) claimRadius else 0, requireWorldGuard, withFingerprint)
        return ClaimStatus(
            rejection = land.rejection ?: regions.rejection,
            lands = land.lands,
            worldGuard = regions.worldGuard,
            fingerprint = land.fingerprint + regions.fingerprint,
        )
    }

    fun rejection(
        chunk: Chunk, playerRadius: Int, claimRadius: Int, requireLands: Boolean = false, requireWorldGuard: Boolean = false,
        allowContainers: Boolean = false, actor: UUID? = null, allowedClaims: ClaimStatus? = null,
        preserved: Set<Int>? = null, allowedEntities: Set<EntityType> = emptySet(),
        claimsOnly: Boolean = false,
        acceptChangedTiles: ((Set<Int>) -> Boolean)? = null,
    ): String? {
        if (!Bukkit.isPrimaryThread()) return "off_thread"
        return protectionRead("chunk_unavailable") {
            // Only force can approve a claim snapshot. A claims-only retry must use
            // live, unapproved claims even when checking compensation.
            val force = allowedClaims != null
            if (claimsOnly && (force || actor != null)) return "claims_changed"
            if (!chunk.isLoaded || (!force && !claimsOnly && !chunk.isEntitiesLoaded)) return "chunk_unavailable"
            val world = chunk.world
            val x = chunk.x
            val z = chunk.z
            val radius = if (claimsOnly) 0 else playerRadius
            if (world.players.any { player ->
                    if (actor != null && player.uniqueId == actor) return@any false
                    val location = player.location
                    abs((location.blockX shr 4).toLong() - x) <= radius &&
                        abs((location.blockZ shr 4).toLong() - z) <= radius
                }
            ) return "player_nearby"
            // This exception is deliberately disjoint from force. No claim may be approved.
            if (claimsOnly) return claimRejection(world, x, z, claimRadius, requireLands, requireWorldGuard, bufferRegions = true)
            readClaims(world, x, z, claimRadius, requireLands, requireWorldGuard, allowedClaims != null)
                .blockingReason(allowedClaims)?.let { return it }
            if (allowedClaims != null && preserved != null) {
                val live = preserved(chunk, allowContainers)
                if (live != preserved && acceptChangedTiles?.invoke(live) != true) return "changed_during_work"
            } else if (hasProtectedTiles(chunk, allowContainers)) return "block_entity"
            if (!force && chunk.entities.any { protectedEntity(it, allowedEntities) }) return "protected_entity"
            null
        }
    }

    fun isProtected(world: World, x: Int, y: Int, z: Int): Boolean =
        !Bukkit.isPrimaryThread() || PaperBlockProtection.isProtected(world.uid, x, y, z)

    private fun protectedEntity(entity: Entity, allowed: Set<EntityType>): Boolean {
        val protectedType = entity is Hanging || entity is ArmorStand || entity is Display || entity is Interaction ||
            entity is Vehicle || entity is AbstractVillager
        if (protectedType && (allowed.isEmpty() || entity.type !in allowed)) return true
        return (entity is Tameable && entity.isTamed) || entity.customName() != null
    }
}

// Overworld 4022 places sensors throughout deep caves. Identical sculk is left completely alone.
internal fun naturalSculk(type: Material) =
    type == Material.SCULK_SENSOR || type == Material.SCULK_CATALYST || type == Material.SCULK_SHRIEKER

internal fun hasProtectedTiles(chunk: Chunk, allowContainers: Boolean = false) = chunk.getTileEntities(false).any {
    !naturalSculk(it.type) && !(allowContainers && it is Container && ContainerEdits.isContainer(it.type))
}

internal fun tileKey(x: Int, y: Int, z: Int) = (y shl 8) or ((x and 15) shl 4) or (z and 15)

// Force can bypass claim ownership, never copy or discard unsupported block-entity data.
// In particular, the Lands main block is a bell above a barrel containing land storage.
internal fun preservedTiles(
    chunk: Chunk, allowContainers: Boolean, removable: ((Sign) -> Boolean)? = null,
): Set<Int> = buildSet {
    for (state in chunk.getTileEntities(false)) {
        if (allowContainers && state is Container && ContainerEdits.isContainer(state.type)) continue
        // Only a confirmed restore may remove an ordinary sign. Never copy a reference sign's data.
        if (state is Sign && removable != null) {
            if (removable(state)) continue
            addAll(SignEdits.supportKeys(state))
        }
        add(tileKey(state.x, state.y, state.z))
        if (state.type == Material.BELL) add(tileKey(state.x, state.y - 1, state.z))
    }
}

/** A missing integration is optional. Losing one seen during this session must stop writes. */
internal class BlockProviders(private val server: Server, required: Set<String>) {
    private var expected = required

    private fun detected() =
        if ("ArcCivs" !in expected && server.pluginManager.getPlugin("ArcCivs") != null) expected + "ArcCivs" else expected

    fun names(): Set<String> = detected().also { expected = it }

    // Only the enforcement path latches newly discovered providers.
    fun debug(): String {
        val current = detected()
        return "защиты блоков=${current.take(8)}, готовы=${available(current)}, omitted=${(current.size - 8).coerceAtLeast(0)}"
    }

    fun ready(): Boolean = protectionRead(false) { available(names()) }

    private fun available(required: Set<String>): Boolean {
        if (required.isEmpty()) return true
        val services = server.servicesManager.getRegistrations(ArcBlockProtectionService::class.java)
        return required.all { name ->
            val current = server.pluginManager.getPlugin(name)
            current != null && current.isEnabled && services.any { it.plugin === current }
        }
    }
}

internal fun interface ClaimGuard {
    fun status(world: World, x: Int, z: Int, radius: Int, required: Boolean, withFingerprint: Boolean): ClaimStatus
    fun serviceSign(sign: Sign): Boolean = false
}

private class OptionalClaimGuard(
    private val plugin: Plugin,
    private val name: String,
    private val apiClass: String,
    unavailable: String,
    private val create: (Plugin) -> ClaimGuard,
) : ClaimGuard {
    private val failure = ClaimStatus(rejection = unavailable)
    private var seen = false
    private var provider: Plugin? = null
    private var guard: ClaimGuard? = null

    override fun serviceSign(sign: Sign): Boolean = guard?.serviceSign(sign) ?: seen

    override fun status(world: World, x: Int, z: Int, radius: Int, required: Boolean, withFingerprint: Boolean): ClaimStatus {
        return protectionRead(failure) {
            val active = plugin.server.pluginManager.getPlugin(name)
            if (active != null) seen = true
            if (active == null || !active.isEnabled) {
                provider = null
                guard = null
                return if (required || seen) failure else ClaimStatus()
            }
            if (provider !== active) {
                provider = active
                guard = null
                Class.forName(apiClass, false, active.javaClass.classLoader)
                guard = create(active)
            }
            val bound = guard ?: return failure
            bound.status(world, x, z, radius, required, withFingerprint)
        }
    }
}

internal interface LandsClaimHealth {
    fun loaded(): Boolean
    fun readable(world: LandWorld): Boolean
    fun locked(world: LandWorld, x: Int, z: Int): Boolean
}

internal class LandsClaims(
    private val lands: LandsIntegration,
    private val provider: Plugin,
    private val health: LandsClaimHealth?,
) : ClaimGuard {
    constructor(plugin: Plugin, provider: Plugin = requireNotNull(plugin.server.pluginManager.getPlugin("Lands"))) :
        this(LandsIntegration.of(plugin), provider, landsDataGetter(provider.pluginMeta.version)?.let { LandsRuntimeHealth(provider, it) })

    private val ready = AtomicBoolean()

    init {
        lands.onLoad { ready.set(true) }
    }

    fun isClaimed(world: World, x: Int, z: Int): Boolean? {
        val landWorld = checkedChunk(world, x, z) ?: return null
        return landWorld.getLandByUnloadedChunk(x, z) != null
    }

    private fun checkedChunk(world: World, x: Int, z: Int): LandWorld? {
        val checks = available() ?: return null
        val current = lands.getWorld(world) ?: return null
        return current.takeIf { it.world === world && checks.readable(it) && !checks.locked(it, x, z) }
    }

    // Rental signs can be registered externally without PDC or a special component.
    // In a claimed chunk a missing loaded container cannot attest that a sign is ordinary.
    override fun serviceSign(sign: Sign): Boolean {
        val x = sign.x shr 4
        val z = sign.z shr 4
        val landWorld = checkedChunk(sign.world, x, z) ?: return true
        val container = landWorld.getContainer(x, z) ?: return landWorld.getLandByUnloadedChunk(x, z) != null
        return container.getLandBlock(null, sign.x, sign.y, sign.z) != null
    }

    override fun status(world: World, x: Int, z: Int, radius: Int, required: Boolean, withFingerprint: Boolean): ClaimStatus {
        val checks = available() ?: return ClaimStatus(rejection = "lands_unavailable")
        val landWorld = lands.getWorld(world) ?: return ClaimStatus(rejection = if (required) "lands_unavailable" else null)
        if (landWorld.world !== world || !checks.readable(landWorld)) return ClaimStatus(rejection = "lands_unavailable")
        var claimed = false
        var digest: MessageDigest? = null
        for (dx in -radius..radius) {
            for (dz in -radius..radius) {
                val chunkX = x + dx
                val chunkZ = z + dz
                if (checks.locked(landWorld, chunkX, chunkZ)) {
                    return ClaimStatus(rejection = "lands_unavailable", lands = claimed)
                }
                if (claimed && !withFingerprint) continue
                val land = landWorld.getLandByUnloadedChunk(chunkX, chunkZ) ?: continue
                claimed = true
                if (withFingerprint) {
                    val hash = digest ?: MessageDigest.getInstance("SHA-256").also { digest = it }
                    val id = checkNotNull(land.ulid)
                    hash.update("$chunkX $chunkZ $id ${land.ownerUID}\n".encodeToByteArray())
                }
            }
        }
        return ClaimStatus(lands = claimed, fingerprint = digest?.fingerprint().orEmpty())
    }

    // Both versions can call onLoad before the synchronous startup data load.
    // Check global health before treating a missing optional world as unmanaged.
    private fun available(): LandsClaimHealth? = health?.takeIf { checks ->
        ready.get() && provider.isEnabled &&
            BlockBreakEvent.getHandlerList().registeredListeners.any { it.plugin === provider } &&
            BlockPlaceEvent.getHandlerList().registeredListeners.any { it.plugin === provider } &&
            checks.loaded()
    }
}

internal fun landsDataGetter(version: String): String? = when (version) {
    "8.9.6" -> "igzHW"
    "9.4.0" -> "ztTjN"
    else -> null
}

/**
 * Lands can hold a registered world whose claim data failed to load.
 * The typed API also reports locked chunks as unclaimed. The exact runtime
 * getters expose Lands' own global failure, world failure and chunk lock states.
 */
private class LandsRuntimeHealth(private val provider: Plugin, dataGetter: String) : LandsClaimHealth {
    private val lookup = MethodHandles.publicLookup()
    private val pluginType = vendorClass("me.angeschossen.lands.Lands").also { check(it === provider.javaClass) }
    private val dataType = vendorClass("me.angeschossen.lands.Dgduf.RLHXh")
    private val worldType = vendorClass("me.angeschossen.lands.Dgduf.RLHXh.ztTjN.UhzX.ztTjN")
    private val getData = getter(pluginType, dataGetter, dataType)
    private val loadFailed = getter(dataType, "wybtH", Boolean::class.java)
    private val worldFailed = getter(worldType, "JHesM", Boolean::class.java)
    private val chunkLocked = getter(worldType, "HXvGq", Boolean::class.java, Int::class.java, Int::class.java)

    override fun loaded(): Boolean = loadFailed.invoke(getData.invoke(provider)) == false

    override fun readable(world: LandWorld): Boolean = worldType.isInstance(world) && worldFailed.invoke(world) == false

    override fun locked(world: LandWorld, x: Int, z: Int): Boolean = chunkLocked.invoke(world, x, z) != false

    private fun vendorClass(name: String): Class<*> = Class.forName(name, false, provider.javaClass.classLoader)

    private fun getter(owner: Class<*>, name: String, result: Class<*>, vararg parameters: Class<*>) =
        lookup.findVirtual(owner, name, MethodType.methodType(result, parameters.toList())).also {
            check(lookup.revealDirect(it).declaringClass === owner)
        }
}

private class WorldGuardClaims : ClaimGuard {
    override fun status(world: World, x: Int, z: Int, radius: Int, required: Boolean, withFingerprint: Boolean): ClaimStatus {
        val regions = WorldGuard.getInstance().platform.regionContainer.get(BukkitAdapter.adapt(world))
            ?: return ClaimStatus(rejection = "worldguard_unavailable")
        val minX = (x - radius) shl 4
        val minZ = (z - radius) shl 4
        val volume = ProtectedCuboidRegion(
            "arcregen_query",
            BlockVector3.at(minX, world.minHeight, minZ),
            BlockVector3.at(((x + radius) shl 4) + 15, world.maxHeight - 1, ((z + radius) shl 4) + 15),
        )
        val overlaps = regions.getApplicableRegions(volume, RegionQuery.QueryOption.NONE)
        if (overlaps.size() == 0) return ClaimStatus()
        if (!withFingerprint) return ClaimStatus(worldGuard = true)

        val digest = MessageDigest.getInstance("SHA-256")
        for (region in overlaps.regions.sortedBy { it.id }) {
            digest.update("${region.id} ${region.minimumPoint} ${region.maximumPoint}\n".encodeToByteArray())
            for (point in region.points) digest.update("$point\n".encodeToByteArray())
        }
        return ClaimStatus(worldGuard = true, fingerprint = digest.fingerprint())
    }
}

private fun MessageDigest.fingerprint(): String = HexFormat.of().formatHex(digest())

internal inline fun <T> protectionRead(unavailable: T, read: () -> T): T = try {
    read()
} catch (_: Exception) {
    unavailable
} catch (_: LinkageError) {
    unavailable
}
