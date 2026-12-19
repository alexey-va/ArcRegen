package ru.arc.regen

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import me.angeschossen.lands.api.LandsIntegration
import me.angeschossen.lands.api.applicationframework.util.ULID
import me.angeschossen.lands.api.land.Land
import me.angeschossen.lands.api.land.LandWorld
import org.bukkit.Chunk
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.World
import org.bukkit.block.BlockState
import org.bukkit.block.Container
import org.bukkit.block.Sign
import org.bukkit.block.data.type.WallSign
import org.bukkit.block.BlockFace
import org.bukkit.entity.ArmorStand
import org.bukkit.entity.Entity
import org.bukkit.entity.EntityType
import org.bukkit.entity.Horse
import org.bukkit.entity.ItemFrame
import org.bukkit.entity.Player
import org.bukkit.entity.Tameable
import org.bukkit.entity.Vehicle
import org.bukkit.event.EventHandler
import org.bukkit.event.HandlerList
import org.bukkit.event.Listener
import org.bukkit.event.block.BlockBreakEvent
import org.bukkit.event.block.BlockPlaceEvent
import org.bukkit.plugin.ServicePriority
import ru.arc.paper.api.ArcBlockProtectionService
import ru.arc.paper.testing.MockBukkitTestRuntime
import ru.arc.paper.testing.failOnUnsupportedMockBukkitOperation
import java.util.UUID

class ChunkGuardsTest : FunSpec({
    test("checks are available without the optional plugin APIs") {
        guardScenario { _, chunk, _, guards ->
            guards.rejection(chunk, 2, 2) shouldBe null
        }
    }

    test("a detected claim plugin without a working API blocks restoration") {
        guardScenario { paper, chunk, _, guards ->
            paper.createSimplePlugin("WorldGuard")
            guards.rejection(chunk, 0, 0) shouldBe "worldguard_unavailable"
            paper.createSimplePlugin("Lands")
            guards.rejection(chunk, 0, 0) shouldBe "lands_unavailable"
        }
    }

    test("required providers are checked before block and entity data are read") {
        guardScenario { _, chunk, world, guards ->
            guards.claimRejection(world, -1, 0, 0) shouldBe null
            guards.claimRejection(world, -1, 0, 0, requireLands = true) shouldBe "lands_unavailable"
            guards.claimRejection(world, -1, 0, 0, requireWorldGuard = true) shouldBe "worldguard_unavailable"
            guards.rejection(chunk, 0, 0, requireLands = true) shouldBe "lands_unavailable"
            guards.rejection(chunk, 0, 0, requireWorldGuard = true) shouldBe "worldguard_unavailable"
            guards.claimStatus(world, -1, 0, 0, true, false).rejection shouldBe "lands_unavailable"
            guards.rejection(chunk, 0, 0, requireWorldGuard = true, allowedClaims = ClaimStatus()) shouldBe "worldguard_unavailable"
            verify(exactly = 0) {
                world.getChunkAt(-1, 0)
                chunk.entities
                chunk.getTileEntities(false)
            }
        }
    }

    test("force applies only to the same snapshot of both claim providers") {
        guardScenario { _, chunk, world, _ ->
            var land = ClaimStatus(lands = true, fingerprint = "land-before")
            var region = ClaimStatus(worldGuard = true, fingerprint = "region-before")
            val guards = ChunkGuards(
                ClaimGuard { _, _, _, _, _, withFingerprint -> if (withFingerprint) land else land.copy(fingerprint = "") },
                ClaimGuard { _, _, _, _, _, withFingerprint -> if (withFingerprint) region else region.copy(fingerprint = "") },
            )
            val proof = guards.claimStatus(world, -1, 0, 2, true, true)
            proof.rejection shouldBe null
            proof.lands shouldBe true
            proof.worldGuard shouldBe true
            proof.claimed shouldBe true
            guards.claimRejection(world, -1, 0, 2, true, true) shouldBe "lands_claim"
            guards.rejection(chunk, 0, 2, allowedClaims = proof) shouldBe null

            land = land.copy(fingerprint = "new-position")
            guards.rejection(chunk, 0, 2, allowedClaims = proof) shouldBe "claims_changed"
            land = land.copy(fingerprint = "land-before")
            region = region.copy(fingerprint = "region-replaced")
            guards.rejection(chunk, 0, 2, allowedClaims = proof) shouldBe "claims_changed"
            region = ClaimStatus()
            guards.rejection(chunk, 0, 2, allowedClaims = proof) shouldBe "claims_changed"
            region = ClaimStatus(rejection = "worldguard_unavailable")
            guards.claimStatus(world, -1, 0, 2, true, true).rejection shouldBe "worldguard_unavailable"
            guards.rejection(chunk, 0, 2, allowedClaims = proof) shouldBe "worldguard_unavailable"
        }
    }

    test("only the two reviewed builds select their exact Lands data getter") {
        landsDataGetter("8.9.6") shouldBe "igzHW"
        landsDataGetter("9.4.0") shouldBe "ztTjN"
        for (version in listOf("", "8.9.7", "9.4", "9.4.0-dev", "9.4.1")) landsDataGetter(version) shouldBe null
    }

    test("mandatory Lands distinguishes wilderness from an incomplete or stale claim index") {
        guardScenario { paper, _, target, _ ->
            val provider = paper.createSimplePlugin("Lands")
            lateinit var markLoaded: Runnable
            val integration = mockk<LandsIntegration> {
                every { onLoad(any()) } answers { markLoaded = firstArg<Runnable>() }
            }
            val landWorld = mockk<LandWorld> {
                every { world } returns target
                every { getLandByUnloadedChunk(any(), any()) } returns null
            }
            val health = mockk<LandsClaimHealth> {
                every { loaded() } returns true
                every { readable(landWorld) } returns true
                every { locked(landWorld, any(), any()) } returns false
            }
            val lands = LandsClaims(integration, provider, health)
            val hooks = TestLandsBlockHooks()
            val x = -17
            val z = 23
            fun normal(radius: Int = 0, required: Boolean = true) =
                lands.status(target, x, z, radius, required, withFingerprint = false).blockingReason()

            normal() shouldBe "lands_unavailable"
            markLoaded.run()
            normal() shouldBe "lands_unavailable"
            paper.server.pluginManager.registerEvents(hooks, provider)
            every { integration.getWorld(target) } returns null
            normal() shouldBe "lands_unavailable"
            normal(required = false) shouldBe null
            every { health.loaded() } returns false
            normal(required = false) shouldBe "lands_unavailable"
            lands.isClaimed(target, x, z) shouldBe null
            every { health.loaded() } returns true

            every { integration.getWorld(target) } returns landWorld
            normal() shouldBe null
            lands.isClaimed(target, x, z) shouldBe false
            val rental = mockk<Sign> {
                every { world } returns target
                every { this@mockk.x } returns -260
                every { this@mockk.z } returns 375
                every { y } returns 68
            }
            val landContainer = mockk<me.angeschossen.lands.api.land.Container>()
            every { landWorld.getContainer(-17, 23) } returns landContainer
            every { landContainer.getLandBlock(null, -260, 68, 375) } returns mockk()
            lands.serviceSign(rental) shouldBe true
            every { landContainer.getLandBlock(null, -260, 68, 375) } returns null
            lands.serviceSign(rental) shouldBe false
            every { landWorld.world } returns mockk<World>()
            normal() shouldBe "lands_unavailable"
            every { landWorld.world } returns target
            every { health.readable(landWorld) } returns false
            normal() shouldBe "lands_unavailable"
            lands.serviceSign(rental) shouldBe true
            every { health.readable(landWorld) } returns true
            every { health.locked(landWorld, x, z) } returns true
            normal() shouldBe "lands_unavailable"
            lands.isClaimed(target, x, z) shouldBe null
            lands.serviceSign(rental) shouldBe true
            every { health.locked(landWorld, x, z) } returns false

            every { landWorld.getLandByUnloadedChunk(x + 1, z - 1) } returns mockk<Land>()
            normal() shouldBe null
            normal(radius = 1) shouldBe "lands_claim"
            every { landWorld.getLandByUnloadedChunk(x, z) } returns mockk<Land>()
            normal() shouldBe "lands_claim"
            lands.isClaimed(target, x, z) shouldBe true
            HandlerList.unregisterAll(hooks)
            normal() shouldBe "lands_unavailable"
        }
    }

    test("Lands fingerprints distinguish moved and replaced claims and a later lock blocks them all") {
        guardScenario { paper, _, target, _ ->
            val provider = paper.createSimplePlugin("Lands")
            val x = -17
            val z = 23
            val owner = UUID.randomUUID()
            val original = testLand("first-synthetic-land", owner)
            val index = mutableMapOf((x - 2 to z - 2) to original)
            val landWorld = mockk<LandWorld> {
                every { world } returns target
                every { getLandByUnloadedChunk(any(), any()) } answers { index[firstArg<Int>() to secondArg<Int>()] }
            }
            val integration = mockk<LandsIntegration> {
                every { onLoad(any()) } answers { firstArg<Runnable>().run() }
                every { getWorld(target) } returns landWorld
            }
            val health = mockk<LandsClaimHealth> {
                every { loaded() } returns true
                every { readable(landWorld) } returns true
                every { locked(landWorld, any(), any()) } returns false
            }
            paper.server.pluginManager.registerEvents(TestLandsBlockHooks(), provider)
            val lands = LandsClaims(integration, provider, health)
            fun status() = lands.status(target, x, z, 2, required = true, withFingerprint = true)

            val bufferOnly = status()
            bufferOnly.lands shouldBe true
            bufferOnly.rejection shouldBe null
            bufferOnly.fingerprint.length shouldBe 64
            status() shouldBe bufferOnly
            index.clear()
            index[x to z] = original
            val direct = status()
            direct.lands shouldBe true
            (direct.fingerprint == bufferOnly.fingerprint) shouldBe false
            index[x to z] = testLand("second-synthetic-land", owner)
            (status().fingerprint == direct.fingerprint) shouldBe false

            every { health.locked(landWorld, x + 2, z + 2) } returns true
            status() shouldBe ClaimStatus(rejection = "lands_unavailable", lands = true)
            lands.status(target, x, z, 2, true, false).blockingReason() shouldBe "lands_unavailable"

            val uncheckedVersion = LandsClaims(integration, provider, null)
            uncheckedVersion.status(target, x, z, 2, false, false).blockingReason() shouldBe "lands_unavailable"
            uncheckedVersion.status(target, x, z, 2, false, true).rejection shouldBe "lands_unavailable"
            uncheckedVersion.isClaimed(target, x, z) shouldBe null
            index.clear()
            uncheckedVersion.status(target, x, z, 0, false, false).blockingReason() shouldBe "lands_unavailable"
        }
    }

    test("claims-only always queries both buffers and rejects newly claimed or unreadable land") {
        guardScenario { _, chunk, world, _ ->
            var land = ClaimStatus()
            var region = ClaimStatus()
            val guards = ChunkGuards(ClaimGuard { _, _, _, radius, _, fingerprint ->
                radius shouldBe 2
                fingerprint shouldBe false
                land
            }, ClaimGuard { _, _, _, radius, _, fingerprint ->
                radius shouldBe 2
                fingerprint shouldBe false
                region
            })
            fun blocked() = guards.rejection(chunk, 2, 2, requireLands = true, requireWorldGuard = true, claimsOnly = true)
            blocked() shouldBe null
            land = ClaimStatus(lands = true)
            blocked() shouldBe "lands_claim"
            land = ClaimStatus(rejection = "lands_unavailable")
            blocked() shouldBe "lands_unavailable"
            land = ClaimStatus()
            region = ClaimStatus(worldGuard = true)
            blocked() shouldBe "worldguard_region"
            region = ClaimStatus(rejection = "worldguard_unavailable")
            blocked() shouldBe "worldguard_unavailable"
            region = ClaimStatus()
            val player = mockk<Player>()
            every { world.players } returns listOf(player)
            every { player.location } returns Location(world, -17.0, 63.0, 15.0)
            blocked() shouldBe null
            every { player.location } returns Location(world, -16.0, 63.0, 15.0)
            blocked() shouldBe "player_nearby"
            verify(exactly = 0) { chunk.entities; chunk.getTileEntities(false) }
        }
    }

    test("the player radius includes diagonals and negative block coordinates") {
        guardScenario { _, chunk, world, guards ->
            val player = mockk<Player>()
            every { world.players } returns listOf(player)
            val actor = UUID.randomUUID()
            every { player.uniqueId } returns actor
            every { player.location } returns Location(world, -17.0, 63.0, 31.0)
            guards.rejection(chunk, 1, 0) shouldBe "player_nearby"
            guards.rejection(chunk, 0, 0) shouldBe null
            every { player.location } returns Location(world, -16.0, 63.0, 15.0)
            guards.rejection(chunk, 0, 0) shouldBe "player_nearby"
            guards.rejection(chunk, 0, 0, actor = actor, allowedClaims = ClaimStatus()) shouldBe null
            val other = mockk<Player> {
                every { uniqueId } returns UUID.randomUUID()
                every { location } returns Location(world, -16.0, 63.0, 15.0)
            }
            every { world.players } returns listOf(player, other)
            guards.rejection(chunk, 0, 0, actor = actor, allowedClaims = ClaimStatus()) shouldBe "player_nearby"
        }
    }

    test("a chunk without loaded block or entity state never forces a load") {
        guardScenario { _, chunk, _, guards ->
            every { chunk.isLoaded } returns false
            guards.rejection(chunk, 0, 0) shouldBe "chunk_unavailable"
            every { chunk.isLoaded } returns true
            every { chunk.isEntitiesLoaded } returns false
            guards.rejection(chunk, 0, 0) shouldBe "chunk_unavailable"
            verify(exactly = 0) {
                chunk.entities
                chunk.getTileEntities(false)
                chunk.load()
            }
        }
    }

    test("a forced plan can work around a Lands bell and its barrel only while both stay protected") {
        guardScenario { _, chunk, _, guards ->
            val bell = mockk<BlockState> {
                every { type } returns Material.BELL
                every { x } returns -16
                every { z } returns 7
                every { y } returns 64
            }
            every { chunk.getTileEntities(false) } returns arrayOf(bell)
            val fixed = preservedTiles(chunk, true)
            fixed shouldBe setOf(tileKey(0, 64, 7), tileKey(0, 63, 7))
            guards.rejection(chunk, 0, 0, preserved = fixed) shouldBe "block_entity"
            guards.rejection(chunk, 0, 0, allowedClaims = ClaimStatus(), preserved = fixed) shouldBe null
            every { bell.y } returns 65
            guards.rejection(chunk, 0, 0, allowedClaims = ClaimStatus(), preserved = fixed) shouldBe "changed_during_work"
        }
    }

    test("a shop on the adjacent edge shields its supporting chest without loading a missing neighbour") {
        guardScenario { _, chunk, world, guards ->
            val chest = mockk<Container> {
                every { x } returns -1
                every { y } returns 70
                every { z } returns 5
                every { type } returns Material.CHEST
            }
            every { chunk.getTileEntities(false) } returns arrayOf<BlockState>(chest)
            guards.preserved(chunk, true) shouldBe setOf(tileKey(-1, 70, 5))
            verify(exactly = 0) { world.getChunkAt(any<Int>(), any<Int>(), any<Boolean>()) }
            val sign = mockk<Sign> {
                every { x } returns 0
                every { y } returns 70
                every { z } returns 5
                every { isPlaced } returns true
                every { type } returns Material.OAK_WALL_SIGN
                every { persistentDataContainer } returns mockk { every { isEmpty } returns false }
                every { blockData } returns mockk<WallSign> { every { facing } returns BlockFace.EAST }
            }
            val neighbor = mockk<Chunk>()
            every { world.isChunkLoaded(0, 0) } returns true
            every { world.getChunkAt(0, 0, false) } returns neighbor
            every { neighbor.getTileEntities(any(), false) } returns listOf(sign)
            guards.preserved(chunk, true) shouldBe setOf(tileKey(-1, 70, 5))
            every { neighbor.getTileEntities(any(), false) } returns emptyList()
            guards.preserved(chunk, true) shouldBe emptySet<Int>()
        }
    }

    test("force ignores non-player entities but still verifies block entities") {
        guardScenario { _, chunk, _, guards ->
            val tile = mockk<BlockState>()
            every { chunk.getTileEntities(false) } returns arrayOf(tile)
            every { tile.type } returns Material.SCULK_SENSOR
            guards.rejection(chunk, 0, 0) shouldBe null
            every { tile.type } returns Material.CHEST
            guards.rejection(chunk, 0, 0) shouldBe "block_entity"
            guards.rejection(chunk, 0, 0, allowedClaims = ClaimStatus()) shouldBe "block_entity"
            every { chunk.getTileEntities(false) } returns emptyArray()
            val pet = mockk<Tameable> { every { isTamed } returns true }
            listOf(mockk<ItemFrame>(), mockk<ArmorStand>(), mockk<Vehicle>(), pet).forEach { entity ->
                every { chunk.entities } returns arrayOf<Entity>(entity)
                guards.rejection(chunk, 0, 0) shouldBe "protected_entity"
                guards.rejection(chunk, 0, 0, allowedClaims = ClaimStatus(), preserved = emptySet()) shouldBe null
            }
        }
    }

    test("each entity must independently pass the type, name and ownership checks") {
        guardScenario { _, chunk, _, guards ->
            fun vehicle(kind: EntityType) = mockk<Vehicle> {
                every { type } returns kind
                every { customName() } returns null
            }
            val pig = vehicle(EntityType.PIG)
            val cart = vehicle(EntityType.CHEST_MINECART)
            val both = setOf(EntityType.PIG, EntityType.CHEST_MINECART)
            fun check(vararg entities: Entity, allowed: Set<EntityType> = both): String? {
                every { chunk.entities } returns arrayOf(*entities)
                return guards.rejection(chunk, 2, 2, allowedEntities = allowed)
            }
            check(pig, allowed = emptySet()) shouldBe "protected_entity"
            check(pig, allowed = setOf(EntityType.PIG)) shouldBe null
            check(cart, allowed = setOf(EntityType.CHEST_MINECART)) shouldBe null
            check(cart, allowed = setOf(EntityType.MINECART)) shouldBe "protected_entity"
            for (single in both) check(pig, cart, allowed = setOf(single)) shouldBe "protected_entity"
            check(pig, cart) shouldBe null
            check(pig, cart, vehicle(EntityType.MINECART)) shouldBe "protected_entity"
            val horse = mockk<Horse> {
                every { type } returns EntityType.HORSE
                every { isTamed } returns true
            }
            check(horse, allowed = setOf(EntityType.HORSE)) shouldBe "protected_entity"
            every { pig.customName() } returns net.kyori.adventure.text.Component.text("Named")
            check(pig, cart) shouldBe "protected_entity"
            val chest = mockk<BlockState> { every { type } returns Material.CHEST }
            every { chunk.getTileEntities(false) } returns arrayOf(chest)
            check(cart) shouldBe "block_entity"
        }
    }

    test("force does not load or inspect entities during preparation, write or rollback") {
        guardScenario { _, chunk, _, guards ->
            every { chunk.isEntitiesLoaded } returns false
            guards.rejection(chunk, 0, 0, allowedClaims = ClaimStatus(), preserved = emptySet()) shouldBe null
            verify(exactly = 0) { chunk.isEntitiesLoaded; chunk.entities }
            guards.rejection(chunk, 0, 0) shouldBe "chunk_unavailable"
            every { chunk.isLoaded } returns false
            guards.rejection(chunk, 0, 0, allowedClaims = ClaimStatus(), preserved = emptySet()) shouldBe "chunk_unavailable"
        }
    }

    test("allowing containers does not waive other chunk and tile protection") {
        guardScenario { _, chunk, _, guards ->
            val barrel = mockk<Container> { every { type } returns Material.BARREL }
            every { chunk.getTileEntities(false) } returns arrayOf<BlockState>(barrel)
            guards.rejection(chunk, 0, 0) shouldBe "block_entity"
            guards.rejection(chunk, 0, 0, allowContainers = true) shouldBe null
            hasProtectedTiles(chunk, allowContainers = true) shouldBe false

            val sign = mockk<BlockState> { every { type } returns Material.OAK_SIGN }
            every { chunk.getTileEntities(false) } returns arrayOf<BlockState>(barrel, sign)
            guards.rejection(chunk, 0, 0, allowContainers = true) shouldBe "block_entity"
        }
    }

    test("ArcCivs is optional until detected and only its current protection service can satisfy it") {
        guardScenario { paper, _, world, guards ->
            val providers = BlockProviders(paper.server, emptySet())
            providers.names() shouldBe emptySet<String>()
            providers.ready() shouldBe true
            BlockProviders(paper.server, setOf("Other")).ready() shouldBe false
            val other = paper.createSimplePlugin("Other")
            val service = ArcBlockProtectionService { _, _, _, _ -> false }
            val api = ArcBlockProtectionService::class.java
            val services = paper.server.servicesManager
            services.register(api, service, other, ServicePriority.High)
            BlockProviders(paper.server, setOf("Other")).ready() shouldBe true
            val civs = paper.createSimplePlugin("ArcCivs")
            providers.names() shouldBe setOf("ArcCivs")
            providers.ready() shouldBe false
            val protection = ArcBlockProtectionService { _, x, _, _ ->
                if (x == 8) error("service unavailable")
                x == 7
            }
            services.register(api, protection, civs, ServicePriority.Low)
            providers.ready() shouldBe true
            guards.isProtected(world, 6, 0, 0) shouldBe false
            guards.isProtected(world, 7, 0, 0) shouldBe true
            guards.isProtected(world, 8, 0, 0) shouldBe true
            services.unregister(api, protection)
            providers.ready() shouldBe false
            services.register(api, protection, civs, ServicePriority.Low)
            providers.ready() shouldBe true
            paper.server.pluginManager.disablePlugin(civs)
            providers.ready() shouldBe false
        }
    }

    test("block protection reads all current registrations at exact coordinates") {
        guardScenario { paper, _, world, guards ->
            val owner = paper.createSimplePlugin("AreaOwner")
            val protect = ArcBlockProtectionService { id, x, y, z ->
                id == world.uid && x == -16 && y == -64 && z == 15
            }
            paper.server.servicesManager.register(ArcBlockProtectionService::class.java, protect, owner, ServicePriority.Low)
            guards.isProtected(world, -16, -64, 15) shouldBe true
            guards.isProtected(world, -17, -64, 15) shouldBe false
            paper.server.servicesManager.unregister(ArcBlockProtectionService::class.java, protect)
            guards.isProtected(world, -16, -64, 15) shouldBe false
        }
    }
})

private fun testLand(id: String, owner: UUID) = mockk<Land> {
    every { ulid } returns object : ULID { override fun toString() = id }
    every { ownerUID } returns owner
}

private class TestLandsBlockHooks : Listener {
    @EventHandler
    fun onBreak(event: BlockBreakEvent) = Unit

    @EventHandler
    fun onPlace(event: BlockPlaceEvent) = Unit
}

private fun guardScenario(scenario: (MockBukkitTestRuntime, Chunk, World, ChunkGuards) -> Unit) {
    MockBukkitTestRuntime.open().use { paper ->
        failOnUnsupportedMockBukkitOperation {
            val worldId = UUID.randomUUID()
            val target = mockk<World> {
                every { uid } returns worldId
                every { players } returns emptyList()
                every { isChunkLoaded(any<Int>(), any<Int>()) } returns false
            }
            val chunk = mockk<Chunk> {
                every { world } returns target
                every { x } returns -1
                every { z } returns 0
                every { isLoaded } returns true
                every { isEntitiesLoaded } returns true
                every { entities } returns emptyArray<Entity>()
                every { getTileEntities(false) } returns emptyArray()
            }
            scenario(paper, chunk, target, ChunkGuards(paper.createSimplePlugin("ArcRegenGuardTest")))
        }
    }
}
