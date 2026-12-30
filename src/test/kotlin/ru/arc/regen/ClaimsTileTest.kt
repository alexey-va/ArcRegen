package ru.arc.regen

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.verify
import org.bukkit.Material
import org.bukkit.block.Block
import org.bukkit.block.BlockState
import org.bukkit.block.TileState
import ru.arc.paper.testing.MockBukkitTestRuntime

class ClaimsTileTest : FunSpec({
    test("tile changes clear the old entity without drops in both directions and for the same material") {
        MockBukkitTestRuntime.open().use { mockkObject(ContainerEdits) {
            val sensor = mockk<TileState> { every { type } returns Material.SCULK_SENSOR }
            val shrieker = mockk<TileState> { every { type } returns Material.SCULK_SHRIEKER }
            val stone = mockk<BlockState> { every { type } returns Material.STONE }
            for ((from, to) in listOf(sensor to shrieker, shrieker to sensor, sensor to sensor,
                stone to shrieker, sensor to stone)) {
                var live = from.type
                val writes = mutableListOf<Material>()
                val block = mockk<Block> {
                    every { type } answers { live }
                }
                every { ContainerEdits.clearWithoutDrops(block) } answers {
                    live = Material.AIR
                    writes.add(live)
                }
                every { to.update(true, false) } answers {
                    if (from is TileState && to is TileState) check(live.isAir)
                    writes.add(to.type)
                    true
                }
                updateClaimState(block, from, to)
                writes shouldBe if (from is TileState) listOf(Material.AIR, to.type) else listOf(to.type)
                verify(exactly = 0) { block.setBlockData(any(), any()) }
            }
        } }
    }

    test("a rejected clear never applies the incoming tile") {
        MockBukkitTestRuntime.open().use { mockkObject(ContainerEdits) {
            val block = mockk<Block> {
                every { type } returns Material.SCULK_SENSOR
            }
            every { ContainerEdits.clearWithoutDrops(block) } throws IllegalStateException("container_unavailable")
            val to = mockk<TileState>()
            shouldThrow<IllegalStateException> {
                updateClaimState(block, mockk<TileState>(), to)
            }.message shouldBe "container_unavailable"
            verify(exactly = 0) { to.update(any(), any()) }
        } }
    }

    test("missing native snapshot support is reported before starting the pass") {
        shouldThrow<IllegalStateException> { ClaimsTile.requireSupported() }.message shouldBe
            "$CLAIMS_ONLY требует чтения данных блока через getSnapshotNBT()"
    }
})
