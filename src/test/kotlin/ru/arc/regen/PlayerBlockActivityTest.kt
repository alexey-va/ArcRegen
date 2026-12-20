package ru.arc.regen

import io.kotest.core.spec.style.FunSpec
import io.papermc.paper.event.player.PlayerPickBlockEvent
import io.papermc.paper.event.player.PlayerPickItemEvent
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.bukkit.Material
import org.bukkit.block.BlockFace
import org.bukkit.block.Container
import org.bukkit.event.block.Action
import org.bukkit.event.block.BlockBreakEvent
import org.bukkit.event.block.BlockPlaceEvent
import org.bukkit.event.inventory.InventoryOpenEvent
import org.bukkit.event.player.PlayerInteractEvent
import org.bukkit.inventory.DoubleChestInventory
import org.bukkit.inventory.Inventory
import ru.arc.paper.testing.MockBukkitTestRuntime

class PlayerBlockActivityTest : FunSpec({
    test("a first click counts at the block, pressure plates, cancelled events and air do not") {
        MockBukkitTestRuntime.open().use { paper ->
            val world = paper.addSimpleWorld("vanilla")
            val player = paper.addPlayer("Builder")
            val block = world.getBlockAt(-17, 100, 31)
            block.type = Material.STONE
            val visited = mutableListOf<ChunkId>()
            val listener = PlayerBlockActivity { w, x, z, actor ->
                actor shouldBe player.uniqueId
                visited.add(ChunkId(w.uid, x shr 4, z shr 4))
            }
            paper.server.pluginManager.registerEvents(listener, paper.createSimplePlugin("ClockTest"))
            fun interact(action: Action, denied: Boolean = false) {
                val event = PlayerInteractEvent(player, action, null, block, BlockFace.UP)
                if (denied) event.isCancelled = true
                paper.callEvent(event)
            }
            interact(Action.PHYSICAL)
            interact(Action.RIGHT_CLICK_BLOCK, denied = true)
            paper.callEvent(PlayerInteractEvent(player, Action.LEFT_CLICK_AIR, null, null, BlockFace.SELF))
            visited.size shouldBe 0
            interact(Action.RIGHT_CLICK_BLOCK)
            interact(Action.LEFT_CLICK_BLOCK)
            // The pick event's constructor gained an ItemStack in 26.3.
            // Dispatch through its actual handler list on both supported APIs.
            val pick = mockk<PlayerPickBlockEvent>()
            every { pick.handlers } returns PlayerPickItemEvent.getHandlerList()
            every { pick.isAsynchronous } returns false
            every { pick.isCancelled } returns false
            every { pick.block } returns block
            every { pick.player } returns player
            paper.callEvent(pick)
            visited shouldBe List(3) { ChunkId(world.uid, -2, 1) }
        }
    }

    test("replacing or breaking containers and signs invalidates even the admin's own pending force") {
        MockBukkitTestRuntime.open().use { paper ->
            val world = paper.addSimpleWorld("vanilla")
            val player = paper.addPlayer("Builder")
            val block = world.getBlockAt(4, 80, 5)
            val actors = mutableListOf<java.util.UUID?>()
            val listener = PlayerBlockActivity { _, _, _, actor -> actors.add(actor) }
            block.type = Material.STONE
            listener.destroy(BlockBreakEvent(block, player))
            block.type = Material.CHEST
            listener.destroy(BlockBreakEvent(block, player))
            val old = block.state
            block.type = Material.STONE
            val place = mockk<BlockPlaceEvent>()
            every { place.canBuild() } returns true
            every { place.player } returns player
            every { place.blockPlaced } returns block
            every { place.blockReplacedState } returns old
            listener.place(place)
            block.type = Material.OAK_SIGN
            listener.destroy(BlockBreakEvent(block, player))
            listener.sign(mockk { every { this@mockk.block } returns block })
            actors shouldBe listOf(player.uniqueId, null, null, null, null)
        }
    }

    test("opening a double chest touches both real halves across the chunk boundary") {
        MockBukkitTestRuntime.open().use { paper ->
            val level = paper.addSimpleWorld("vanilla")
            fun half(pos: Int): Inventory {
                val tile = mockk<Container> {
                    every { isPlaced } returns true
                    every { world } returns level
                    every { x } returns pos
                    every { z } returns -16
                }
                return mockk { every { getHolder(false) } returns tile }
            }
            val left = half(-1)
            val right = half(0)
            val double = mockk<DoubleChestInventory> {
                every { leftSide } returns left
                every { rightSide } returns right
            }
            val visited = mutableListOf<ChunkId>()
            val listener = PlayerBlockActivity { w, x, z, _ -> visited.add(ChunkId(w.uid, x shr 4, z shr 4)) }
            listener.open(mockk<InventoryOpenEvent> { every { inventory } returns double })
            visited shouldBe listOf(ChunkId(level.uid, -1, -1), ChunkId(level.uid, 0, -1))
            val virtual = mockk<Inventory> { every { getHolder(false) } returns null }
            listener.open(mockk<InventoryOpenEvent> { every { inventory } returns virtual })
            visited.size shouldBe 2
        }
    }
})
