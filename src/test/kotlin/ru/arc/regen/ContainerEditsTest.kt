package ru.arc.regen

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.verify
import org.bukkit.ChunkSnapshot
import org.bukkit.Material
import org.bukkit.World
import org.bukkit.block.Block
import org.bukkit.block.Biome
import org.bukkit.block.BlockFace
import org.bukkit.block.Chest
import org.bukkit.block.Container
import org.bukkit.block.data.BlockData
import org.bukkit.block.data.type.Chest as ChestData
import org.bukkit.entity.HumanEntity
import org.bukkit.inventory.Inventory
import ru.arc.paper.testing.MockBukkitTestRuntime

class ContainerEditsTest : FunSpec({
    test("a sign on the site of a future double chest preserves both halves and the biome cell") {
        MockBukkitTestRuntime.open().use {
            val air = data(Material.AIR)
            val sign = data(Material.OAK_WALL_SIGN)
            val left = chestData(Material.CHEST, ChestData.Type.LEFT, BlockFace.NORTH)
            val right = chestData(Material.CHEST, ChestData.Type.RIGHT, BlockFace.NORTH)
            fun snapshot(source: Boolean) = mockk<ChunkSnapshot> {
                every { x } returns 0
                every { z } returns 0
                every { getBlockData(any(), any(), any()) } returns air
                every { getBlockData(0, 0, 0) } returns if (source) left else sign
                every { getBlockData(1, 0, 0) } returns if (source) right else air
                every { getBiome(0, 0, 0) } returns if (source) Biome.PLAINS else Biome.DESERT
            }
            val diff = TerrainDiff.compare(
                snapshot(false), snapshot(true), 0, 4, Clip(0, 0, 3, 3), expireContainers = true,
                tileTypes = setOf(Material.OAK_WALL_SIGN, Material.CHEST), force = true,
            )
            diff.protectedTiles shouldBe 1
            diff.kept shouldBe 1
            diff.size shouldBe 0
        }
    }

    test("a palette-only bell protects the barrel below it and the matching biome cell") {
        MockBukkitTestRuntime.open().use {
            val air = data(Material.AIR)
            val barrel = data(Material.BARREL)
            val bell = data(Material.BELL)
            val nest = data(Material.BEE_NEST)
            fun snapshot(source: Boolean) = mockk<ChunkSnapshot> {
                every { x } returns 0
                every { z } returns 0
                every { getBlockData(any(), any(), any()) } returns air
                every { getBlockType(any(), any(), any()) } returns Material.AIR
                every { getBlockData(1, 0, 0) } returns if (source) air else barrel
                every { getBlockType(1, 1, 0) } returns Material.BELL
                every { getBlockData(1, 1, 0) } returns bell
                every { getBlockType(4, 0, 0) } returns Material.BEE_NEST
                every { getBlockData(4, 0, 0) } returns nest
                every { getBiome(any(), any(), any()) } returns if (source) Biome.PLAINS else Biome.DESERT
            }
            val diff = TerrainDiff.compare(
                snapshot(false), snapshot(true), 0, 4, Clip(0, 0, 11, 3), expireContainers = true,
                tileTypes = setOf(Material.BARREL, Material.BELL, Material.BEE_NEST), force = true,
            )
            diff.protectedTiles shouldBe 1
            diff.containers.size shouldBe 0
            diff.biomes.single().x shouldBe 8
            diff.protectedAt(0, setOf(tileKey(4, 0, 0))) shouldBe false
            diff.protectedAt(0, setOf(tileKey(11, 3, 3))) shouldBe true
        }
    }

    test("both no-drop hooks are detected by signature, independent of the server label") {
        class NoArgument { fun revertPlace() = true }
        class WithFlag { fun revertPlace(flag: Boolean) = !flag }
        class WrongParameter { fun revertPlace(flag: Int) = flag == 0 }
        class WrongResult { fun revertPlace() = Unit }
        ContainerEdits.removalMethod(NoArgument::class.java)?.invoke(NoArgument()) shouldBe true
        ContainerEdits.removalMethod(WithFlag::class.java)?.invoke(WithFlag(), false) shouldBe true
        ContainerEdits.removalMethod(WrongParameter::class.java) shouldBe null
        ContainerEdits.removalMethod(WrongResult::class.java) shouldBe null
    }

    test("expiry fails closed without a CraftBlockState removal method") {
        ContainerEdits.supportsExpiry() shouldBe false
        MockBukkitTestRuntime.open().use {
            val fixture = ContainerEditFixture()
            shouldThrow<IllegalStateException> {
                ContainerEdits.replace(fixture.block, fixture.target, fixture.originalState)
            }.message shouldBe "container_unavailable"
            fixture.writes shouldBe emptyList()
            verify(exactly = 0) { fixture.originalState.update(any(), any()) }
        }
    }

    test("the boundary leaves only the linked pair intact, not the surrounding terrain") {
        val air = data(Material.AIR)
        val marker = Change(14, 70, 0, data(Material.OAK_PLANKS), air)
        val half = Change(15, 70, 0, chestData(Material.CHEST, ChestData.Type.LEFT, BlockFace.NORTH), air)
        val barrel = Change(0, 60, 2, data(Material.BARREL), air)
        val diff = TerrainDiff.planContainers(listOf(marker), emptyList(), listOf(half, barrel), Clip())
        diff.blocks shouldBe listOf(marker)
        diff.containers shouldBe listOf(barrel)
        diff.kept shouldBe 1
        diff.size shouldBe 2
        diff.containerStart shouldBe 1
    }

    test("both halves move to the same final bounded step even across a batch boundary") {
        val air = data(Material.AIR)
        val barrel = data(Material.BARREL)
        val singles = List(15) { Change(it, 5, 0, barrel, air) }
        val left = Change(0, 10, 0, chestData(Material.CHEST, ChestData.Type.LEFT, BlockFace.NORTH), air)
        val right = Change(1, 10, 0, chestData(Material.CHEST, ChestData.Type.RIGHT, BlockFace.NORTH), air)
        val diff = TerrainDiff.planContainers(emptyList(), emptyList(), singles + left + right, Clip())
        diff.batchEnds shouldBe setOf(15, 17)
        val protectedHalf = diff.containers.last().let { setOf(tileKey(it.x, it.y, it.z)) }
        diff.protectedAt(14, protectedHalf) shouldBe false
        diff.protectedAt(15, protectedHalf) shouldBe true
        diff.protectedAt(16, protectedHalf) shouldBe true
        diff.undoStart(16) shouldBe 15
        diff.undoStart(14) shouldBe 14
        val protectedBarrel = setOf(tileKey(5, 5, 0))
        (0 until diff.size).filter { diff.protectedAt(it, protectedBarrel) } shouldBe listOf(5)
        diff.containers.takeLast(2) shouldBe listOf(left, right)
        diff.kept shouldBe 0
    }

    test("ordinary blocks never read tile state or look up a neighbour") {
        val block = mockk<Block> { every { type } returns Material.STONE }
        ContainerEdits.check(block, data(Material.DIRT)) { _, _, _ -> error("unrelated position") } shouldBe null
        ContainerEdits.capture(block) shouldBe null
        verify(exactly = 0) { block.getState(any()) }
    }

    test("a double chest checks clip coordinates and the live viewers on its other half") {
        val targetWorld = mockk<World>()
        val edited = mockk<Block> {
            every { world } returns targetWorld
            every { x } returns -2
            every { y } returns 64
            every { z } returns 8
            every { type } returns Material.WEATHERED_COPPER_CHEST
            every { blockData } returns chestData(Material.WEATHERED_COPPER_CHEST, ChestData.Type.LEFT, BlockFace.NORTH)
            every { getState(false) } returns liveChest(emptyList())
        }
        val partner = mockk<Block> { every { type } returns Material.WEATHERED_COPPER_CHEST }
        every { targetWorld.getBlockAt(-1, 64, 8) } returns partner

        val air = data(Material.AIR)
        ContainerEdits.check(edited, air) { x, _, _ -> x == -2 } shouldBe "container_boundary"
        verify(exactly = 0) { targetWorld.getBlockAt(any<Int>(), any<Int>(), any<Int>()) }

        val viewers = mutableListOf(mockk<HumanEntity>())
        every { partner.getState(false) } returns liveChest(viewers)
        ContainerEdits.check(edited, air) { x, y, z -> x in -2..-1 && y == 64 && z == 8 } shouldBe "container_viewed"
        viewers.clear()
        ContainerEdits.check(edited, air) { _, _, _ -> true } shouldBe null
        verify(exactly = 0) {
            edited.getState(true)
            partner.getState(true)
        }
    }

    test("placing a future double chest across the chunk boundary does not read the other chunk") {
        val block = mockk<Block> {
            every { x } returns -1
            every { y } returns 64
            every { z } returns 8
            every { type } returns Material.STONE
            every { blockData } returns data(Material.STONE)
        }
        ContainerEdits.check(block, chestData(Material.TRAPPED_CHEST, ChestData.Type.RIGHT, BlockFace.SOUTH)) { _, _, _ -> true } shouldBe
            "container_boundary"
        verify(exactly = 0) {
            block.world
            block.getState(any())
        }
    }

    test("regeneration discards an expired container even if the replacement has the same material") {
        MockBukkitTestRuntime.open().use {
            val fixture = ContainerEditFixture()
            val snapshot = ContainerEdits.capture(fixture.block)
            snapshot shouldBe fixture.originalState
            fixture.withRemoval { ContainerEdits.replace(fixture.block, fixture.target, snapshot) }
            fixture.writes shouldBe listOf(Material.AIR, Material.BARREL)
            fixture.block.blockData shouldBe fixture.target
            verify(exactly = 0) {
                fixture.originalState.inventory
                fixture.originalState.snapshotInventory
            }

            val items = mockk<Inventory> { every { isEmpty } returns false }
            every { fixture.currentState.snapshotInventory } returns items
            shouldThrow<IllegalStateException> {
                ContainerEdits.restore(fixture.block, fixture.original, snapshot)
            }.message shouldBe "changed_during_work"
            fixture.block.blockData shouldBe fixture.target

            every { items.isEmpty } returns true
            ContainerEdits.restore(fixture.block, fixture.original, snapshot)
            verify(exactly = 1) { fixture.originalState.update(true, false) }
            fixture.block.blockData shouldBe fixture.original
        }
    }

    test("a failed write after resetting a container restores its saved state immediately") {
        MockBukkitTestRuntime.open().use {
            val fixture = ContainerEditFixture().apply { failPlacement = true }
            val snapshot = ContainerEdits.capture(fixture.block)
            shouldThrow<IllegalStateException> {
                fixture.withRemoval { ContainerEdits.replace(fixture.block, fixture.target, snapshot) }
            }.message shouldBe "failed target placement"
            fixture.block.blockData shouldBe fixture.original
            verify(exactly = 1) { fixture.originalState.update(true, false) }
        }
    }
})

private class ContainerEditFixture {
    val original = data(Material.BARREL)
    val target = data(Material.BARREL)
    var failPlacement = false
    val writes = mutableListOf<Material>()
    private var current = original
    fun withRemoval(test: () -> Unit) = mockkObject(ContainerEdits) {
        every { ContainerEdits.supportsExpiry() } returns true
        every { ContainerEdits.clearWithoutDrops(block) } answers {
            current = data(Material.AIR)
            writes.add(Material.AIR)
        }
        test()
    }

    val block = mockk<Block> {
        every { type } answers { current.material }
        every { blockData } answers { current }
        every { setBlockData(any(), false) } answers {
            val replacement = firstArg<BlockData>()
            if (replacement === target && failPlacement) error("failed target placement")
            current = replacement
            writes.add(replacement.material)
        }
    }
    val originalState = mockk<Container> {
        every { isPlaced } returns true
        every { type } returns original.material
        every { blockData } returns original
        every { this@mockk.block } returns this@ContainerEditFixture.block
        every { update(true, false) } answers {
            current = original
            true
        }
    }
    val currentState = mockk<Container> {
        every { isPlaced } returns true
        every { isLocked } returns false
        every { customName() } returns null
        every { persistentDataContainer } returns mockk { every { isEmpty } returns true }
    }

    init {
        every { block.getState(true) } answers { if (current === original) originalState else currentState }
        every { block.getState(false) } returns originalState
    }
}

private fun data(value: Material) = mockk<BlockData> { every { material } returns value }

private fun chestData(value: Material, half: ChestData.Type, face: BlockFace) = mockk<ChestData> {
    every { material } returns value
    every { type } returns half
    every { facing } returns face
}

private fun liveChest(people: List<HumanEntity>) = mockk<Chest> {
    every { isPlaced } returns true
    every { blockInventory } returns mockk { every { viewers } returns people }
}
