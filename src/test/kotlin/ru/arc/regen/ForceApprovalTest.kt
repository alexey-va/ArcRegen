package ru.arc.regen

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.bukkit.Chunk
import org.bukkit.Material
import org.bukkit.block.Barrel
import org.bukkit.block.Block
import org.bukkit.block.BlockState
import org.bukkit.block.data.BlockData
import ru.arc.paper.testing.MockBukkitTestRuntime

class ForceApprovalTest : FunSpec({
    test("the short prompt never takes terrain snapshots and signs the exact inventory positions and loot") {
        MockBukkitTestRuntime.open().use {
            val chunk = mockk<Chunk>()
            val data = Material.BARREL.createBlockData()
            fun barrel(xPos: Int, height: Int): Barrel {
                val tile = mockk<Barrel> {
                    every { type } returns Material.BARREL
                    every { x } returns xPos
                    every { y } returns height
                    every { z } returns -1
                    every { isPlaced } returns true
                    every { isSnapshot } returns true
                    every { hasLootTable() } returns true
                    every { lootTable } returns null
                    every { seed } returns 123L
                }
                val block = mockk<Block> {
                    every { type } returns Material.BARREL
                    every { blockData } returns data
                    every { getState(true) } returns tile
                }
                every { chunk.getBlock(xPos and 15, height, 15) } returns block
                return tile
            }
            val low = barrel(-3, -64)
            val high = barrel(-1, 319)
            val key = tileKey(-3, -64, -1)
            every { chunk.getTileEntities(false) } returns arrayOf<BlockState>(high, low)
            val first = ForceApproval(chunk, true, emptySet())
            first.step(chunk) shouldBe null
            val proof = checkNotNull(first.step(chunk))
            first.matches(key, data, ContainerEdits.fingerprint(low)) shouldBe true
            first.matches(key + 1, data, ContainerEdits.fingerprint(low)) shouldBe false
            every { chunk.getTileEntities(false) } returns arrayOf<BlockState>(low, high)
            val reverse = ForceApproval(chunk, true, emptySet())
            reverse.step(chunk) shouldBe null
            reverse.step(chunk) shouldBe proof
            every { low.seed } returns 999L
            val changed = ForceApproval(chunk, true, emptySet())
            changed.step(chunk) shouldBe null
            (checkNotNull(changed.step(chunk)) == proof) shouldBe false
            first.matches(key, data, ContainerEdits.fingerprint(low)) shouldBe false
            val protected = ForceApproval(chunk, true, setOf(key))
            (checkNotNull(protected.step(chunk)) == proof) shouldBe false
            verify(exactly = 0) {
                chunk.getChunkSnapshot(any(), any(), any())
                low.snapshotInventory
                high.snapshotInventory
            }
        }
    }

    test("a protected barrel or disabled inventory expiry never reads its contents") {
        val chunk = mockk<Chunk>()
        val state = mockk<Barrel> {
            every { type } returns Material.BARREL
            every { x } returns 15
            every { y } returns 4
            every { z } returns 8
        }
        every { chunk.getTileEntities(false) } returns arrayOf<BlockState>(state)
        val digest = ForceApproval(chunk, false, emptySet()).step(chunk)
        ForceApproval(chunk, true, setOf(tileKey(15, 4, 8))).step(chunk) shouldBe digest
        verify(exactly = 0) { chunk.getBlock(any(), any(), any()) }
    }

    test("FAWE batches only bounded runs of terrain, leaving all sensitive writes to their own handlers") {
        fun dataOf(type: Material) = mockk<BlockData> { every { material } returns type }
        val block = Change(0, 0, 0, dataOf(Material.STONE), dataOf(Material.AIR))
        val changes = MutableList(600) { block }
        batchEnd(changes, 0) shouldBe 512
        batchEnd(changes, 580) shouldBe 580
        batchEnd(changes, 604) shouldBe 604
        changes[45] = block.copy(before = dataOf(Material.OAK_WALL_HANGING_SIGN))
        changes[112] = block.copy(after = dataOf(Material.CHEST))
        changes[160] = block.copy(before = dataOf(Material.STONECUTTER))
        batchEnd(changes, 0) shouldBe 45
        batchEnd(changes, 45) shouldBe 45
        batchEnd(changes, 46) shouldBe 112
        batchEnd(changes, 112) shouldBe 112
        batchEnd(changes, 113) shouldBe 160
        batchEnd(changes, 160) shouldBe 160
    }
})
