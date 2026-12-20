package ru.arc.regen

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import net.coreprotect.CoreProtectAPI
import org.bukkit.Material
import org.bukkit.block.Block
import org.bukkit.block.BlockState
import org.bukkit.block.data.BlockData
import org.bukkit.block.data.Orientable
import org.bukkit.plugin.Plugin
import ru.arc.paper.testing.MockBukkitTestRuntime
import java.util.logging.Level
import java.util.logging.Logger

class BlockHistoryTest : FunSpec({
    test("only verified CoreProtect releases can use the internal consumer") {
        supportsHistoryQueue("23.2", 11) shouldBe true
        supportsHistoryQueue("25.0", 13) shouldBe true
        supportsHistoryQueue("25.0", 11) shouldBe false
        supportsHistoryQueue("25.1", 13) shouldBe false
    }

    test("empty sections can read back ordinary air after a cave-air removal, including FAWE and undo") {
        MockBukkitTestRuntime.open().use { paper ->
            val log = HistoryFixture()
            val chunk = paper.addSimpleWorld("target").getChunkAt(0, 0)
            val block = chunk.getBlock(2, 0, 7)
            val air = Material.AIR.createBlockData()
            val cave = Material.CAVE_AIR.createBlockData()
            val stone = Material.STONE.createBlockData()
            val removal = Change(2, 0, 7, stone, cave)
            block.setStateForTest(stone)
            log.history.edit(block, removal) { block.setStateForTest(air) }
            val rollback = QueueRollback(TerrainConflict())
            rollback.undo(removal, { block.blockData }) {
                log.history.edit(block, removal.direction(true)) { block.setStateForTest(stone) }
            } shouldBe true
            log.history.batch(chunk, listOf(removal), 0, 1) { block.setStateForTest(air) }
            log.rows.map { it.first to it.second.type } shouldBe listOf(
                "-" to Material.STONE, "+" to Material.STONE, "-" to Material.STONE,
            )
            block.setStateForTest(Material.WATER.createBlockData())
            rollback.undo(removal, { block.blockData }) { error("must preserve water") } shouldBe false
            rollback.changed shouldBe 1
            val water = removal.copy(before = block.blockData)
            shouldThrow<IllegalStateException> { log.history.edit(block, water) {} }.message shouldBe "block_write_failed"
            log.rows.size shouldBe 3
        }
    }

    test("removal, placement, state-only replacement and guarded compensation use real world snapshots") {
        MockBukkitTestRuntime.open().use { paper ->
            val log = HistoryFixture()
            val block = paper.addSimpleWorld("target").getBlockAt(-17, 75, 47)
            val vertical = Material.OAK_LOG.createBlockData()
            val horizontal = (vertical.clone() as Orientable).apply { axis = org.bukkit.Axis.X }
            val air = Material.AIR.createBlockData()
            val c = Change(15, 75, 15, vertical, horizontal)
            block.setStateForTest(vertical)
            for (change in listOf(c, c.direction(true), c.copy(after = air), c.copy(before = air))) {
                log.history.edit(block, change) { block.setStateForTest(change.after) }
            }
            log.rows.map { it.first to it.second.blockData } shouldBe listOf(
                "-" to vertical, "+" to horizontal, "-" to horizontal, "+" to vertical,
                "-" to vertical, "+" to horizontal,
            )
            log.rows.all { (_, state) -> state.location == block.location } shouldBe true
            log.history.status().contains("удалений=3, установок=3, ошибок=0") shouldBe true
        }
    }

    test("a write with the right material but the wrong axis is neither confirmed nor rolled back over a later edit") {
        MockBukkitTestRuntime.open().use { paper ->
            val log = HistoryFixture()
            val block = paper.addSimpleWorld("target").getBlockAt(-17, 75, 47)
            fun logData(axis: org.bukkit.Axis) = (Material.OAK_LOG.createBlockData() as Orientable).apply { this.axis = axis }
            val change = Change<BlockData>(15, 75, 15, logData(org.bukkit.Axis.Y), logData(org.bukkit.Axis.X))
            val other = logData(org.bukkit.Axis.Z)
            block.setStateForTest(change.before)
            val failure = shouldThrow<IllegalStateException> {
                log.history.edit(block, change) { block.setStateForTest(other) }
            }
            failure.message shouldBe "block_write_failed"
            log.rows shouldBe emptyList()

            val rollback = QueueRollback(TerrainConflict())
            rollback.undo(change, { block.blockData }) { error("must preserve the new axis") } shouldBe false
            block.blockData shouldBe other
            rollback.changed shouldBe 1
            rollback.canSkip(failure, 1, 0, true, false) shouldBe false
        }
    }

    test("a failed FAWE flush records only positions that really changed, including the tail after a gap") {
        MockBukkitTestRuntime.open().use { paper ->
            val log = HistoryFixture()
            val chunk = paper.addSimpleWorld("target").getChunkAt(-1, 2)
            val changes = (0..5).map { x ->
                val c = Change(x, 76, 2, Material.STONE.createBlockData(), Material.DIRT.createBlockData())
                chunk.getBlock(x, c.y, c.z).setStateForTest(c.before)
                c
            }
            shouldThrow<IllegalArgumentException> {
                log.history.batch(chunk, changes, 1, 5) {
                    for (i in listOf(1, 4)) chunk.getBlock(i, 76, 2).setStateForTest(changes[i].after)
                    throw IllegalArgumentException("flush")
                }
            }.message shouldBe "flush"
            log.rows.map { it.second.x to it.second.type } shouldBe listOf(
                -15 to Material.STONE, -15 to Material.DIRT, -12 to Material.STONE, -12 to Material.DIRT,
            )
            shouldThrow<IllegalStateException> { log.history.batch(chunk, changes, 2, 4) {} }
            log.rows.size shouldBe 4
        }
    }

    test("an unchanged block is never logged and a rejected write locks new work without blocking compensation") {
        MockBukkitTestRuntime.open().use { paper ->
            val log = HistoryFixture()
            val block = paper.addSimpleWorld("target").getBlockAt(0, 76, 0)
            val c = Change(0, 76, 0, Material.AIR.createBlockData(), Material.STONE.createBlockData())
            block.setStateForTest(c.before)
            shouldThrow<IllegalStateException> { log.history.edit(block, c) {} }
            log.rows.size shouldBe 0
            every { log.api.logPlacement(any(), any<BlockState>()) } returns false
            log.history.edit(block, c) { block.setStateForTest(c.after) }
            log.history.ready shouldBe false
            log.history.edit(block, c.direction(true)) { block.setStateForTest(c.before) }
            block.type shouldBe Material.AIR
            log.history.status().contains("ошибок=1") shouldBe true
            verify(exactly = 0) { log.api.logRemoval(any(), any<BlockState>()) }
        }
    }

    test("a failed removal leaves no orphan placement or inverse, earlier accepted edits can still be undone") {
        MockBukkitTestRuntime.open().use { paper ->
            val log = HistoryFixture()
            val world = paper.addSimpleWorld("target")
            val block = world.getBlockAt(0, 76, 0)
            val previous = world.getBlockAt(1, 76, 0)
            val c = Change(0, 76, 0, Material.STONE.createBlockData(), Material.DIRT.createBlockData())
            for (b in listOf(previous, block)) b.setStateForTest(c.before)
            log.history.edit(previous, c) { previous.setStateForTest(c.after) }
            every { log.api.logRemoval(any(), match<BlockState> { it.x == 0 }) } throws NoSuchMethodError()
            log.history.edit(block, c) { block.setStateForTest(c.after) }
            log.history.ready shouldBe false
            for (b in listOf(block, previous)) {
                log.history.edit(b, c.direction(true)) { b.setStateForTest(c.before) }
                b.type shouldBe Material.STONE
            }
            log.rows.map { it.first to it.second.type } shouldBe listOf(
                "-" to Material.STONE, "+" to Material.DIRT, "-" to Material.DIRT, "+" to Material.STONE,
            )
            log.rows.all { it.second.x == 1 } shouldBe true
            log.history.status().contains("logRemoval/NoSuchMethodError") shouldBe true
        }
    }

    test("a consumer halting during a successful API call blocks new writes but not compensation") {
        MockBukkitTestRuntime.open().use { paper ->
            var halted = false
            val log = HistoryFixture { halted }
            val block = paper.addSimpleWorld("target").getBlockAt(0, 76, 0)
            val change = Change(0, 76, 0, Material.AIR.createBlockData(), Material.STONE.createBlockData())
            every { log.api.logPlacement(any(), any<BlockState>()) } answers { halted = true; true }
            log.history.ready shouldBe true
            log.history.edit(block, change) { block.setStateForTest(change.after) }
            log.history.healthy shouldBe false
            log.history.edit(block, change.direction(true)) { block.setStateForTest(change.before) }
            block.type shouldBe Material.AIR
            halted = false
            log.history.ready shouldBe false
            log.history.status().contains("установок=0, ошибок=1") shouldBe true
        }
    }

    test("a disabled API or plugin prevents logging readiness") {
        val log = HistoryFixture()
        log.history.ready shouldBe true
        every { log.api.isEnabled } returns false
        log.history.ready shouldBe false
        every { log.api.isEnabled } returns true
        every { log.provider.isEnabled } returns false
        log.history.ready shouldBe false
        verify(exactly = 0) { log.api.logPlacement(any(), any<BlockState>()) }
    }
})

// BlockMock.setBlockData alone leaves getState() pointing to the initial snapshot.
private fun Block.setStateForTest(data: BlockData) {
    type = data.material
    setBlockData(data, false)
    state.blockData = data
}

private class HistoryFixture(halted: () -> Boolean = { false }) {
    val rows = mutableListOf<Pair<String, BlockState>>()
    val provider = mockk<Plugin> { every { isEnabled } returns true }
    val api = mockk<CoreProtectAPI> {
        every { isEnabled } returns true
        every { logRemoval("#ArcRegen", any<BlockState>()) } answers { rows.add("-" to secondArg<BlockState>()) }
        every { logPlacement("#ArcRegen", any<BlockState>()) } answers { rows.add("+" to secondArg<BlockState>()) }
    }
    val history = BlockHistory(provider, api, Logger.getAnonymousLogger().apply { level = Level.OFF }, persistenceHalted = halted)
}
