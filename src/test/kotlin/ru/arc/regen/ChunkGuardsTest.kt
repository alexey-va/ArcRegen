package ru.arc.regen

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import me.angeschossen.lands.api.LandsIntegration
import me.angeschossen.lands.api.land.Land
import me.angeschossen.lands.api.land.LandWorld
import org.bukkit.Chunk
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.World
import org.bukkit.block.BlockState
import org.bukkit.block.Container
import org.bukkit.entity.ArmorStand
import org.bukkit.entity.Entity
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
            verify(exactly = 0) {
                world.getChunkAt(-1, 0)
                chunk.entities
                chunk.getTileEntities(false)
            }
        }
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
                every { readable(landWorld) } returns true
                every { locked(landWorld, any(), any()) } returns false
            }
            val lands = LandsClaims(integration, provider, health)
            val hooks = TestLandsBlockHooks()
            val x = -17
            val z = 23

            lands.rejection(target, x, z, 0, true) shouldBe "lands_unavailable"
            markLoaded.run()
            lands.rejection(target, x, z, 0, true) shouldBe "lands_unavailable"
            paper.server.pluginManager.registerEvents(hooks, provider)
            every { integration.getWorld(target) } returns null
            lands.rejection(target, x, z, 0, true) shouldBe "lands_unavailable"
            lands.rejection(target, x, z, 0, false) shouldBe null

            every { integration.getWorld(target) } returns landWorld
            lands.rejection(target, x, z, 0, true) shouldBe null
            every { landWorld.world } returns mockk<World>()
            lands.rejection(target, x, z, 0, true) shouldBe "lands_unavailable"
            every { landWorld.world } returns target
            every { health.readable(landWorld) } returns false
            lands.rejection(target, x, z, 0, true) shouldBe "lands_unavailable"
            every { health.readable(landWorld) } returns true
            every { health.locked(landWorld, x, z) } returns true
            lands.rejection(target, x, z, 0, true) shouldBe "lands_unavailable"
            lands.isClaimed(target, x, z) shouldBe null
            every { health.locked(landWorld, x, z) } returns false

            every { landWorld.getLandByUnloadedChunk(x + 1, z - 1) } returns mockk<Land>()
            lands.rejection(target, x, z, 0, true) shouldBe null
            lands.rejection(target, x, z, 1, true) shouldBe "lands_claim"
            every { landWorld.getLandByUnloadedChunk(x, z) } returns mockk<Land>()
            lands.rejection(target, x, z, 0, true) shouldBe "lands_claim"
            HandlerList.unregisterAll(hooks)
            lands.rejection(target, x, z, 0, true) shouldBe "lands_unavailable"
        }
    }

    test("the player radius includes diagonals and negative block coordinates") {
        guardScenario { _, chunk, world, guards ->
            val player = mockk<Player>()
            every { world.players } returns listOf(player)
            every { player.location } returns Location(world, -17.0, 63.0, 31.0)
            guards.rejection(chunk, 1, 0) shouldBe "player_nearby"
            guards.rejection(chunk, 0, 0) shouldBe null
            every { player.location } returns Location(world, -16.0, 63.0, 15.0)
            guards.rejection(chunk, 0, 0) shouldBe "player_nearby"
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

    test("block entities and player possessions keep the whole chunk out of regeneration") {
        guardScenario { _, chunk, _, guards ->
            val tile = mockk<BlockState>()
            every { chunk.getTileEntities(false) } returns arrayOf(tile)
            every { tile.type } returns Material.SCULK_SENSOR
            guards.rejection(chunk, 0, 0) shouldBe null
            every { tile.type } returns Material.CHEST
            guards.rejection(chunk, 0, 0) shouldBe "block_entity"
            every { chunk.getTileEntities(false) } returns emptyArray()
            val pet = mockk<Tameable> { every { isTamed } returns true }
            listOf(mockk<ItemFrame>(), mockk<ArmorStand>(), mockk<Vehicle>(), pet).forEach { entity ->
                every { chunk.entities } returns arrayOf<Entity>(entity)
                guards.rejection(chunk, 0, 0) shouldBe "protected_entity"
            }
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
