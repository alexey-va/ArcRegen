package ru.arc.regen

import io.papermc.paper.event.player.PlayerPickBlockEvent
import org.bukkit.Material
import org.bukkit.World
import org.bukkit.block.Block
import org.bukkit.block.BlockState
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.block.Action
import org.bukkit.event.block.BlockBreakEvent
import org.bukkit.event.block.BlockMultiPlaceEvent
import org.bukkit.event.block.BlockPlaceEvent
import org.bukkit.event.block.SignChangeEvent
import org.bukkit.event.inventory.InventoryClickEvent
import org.bukkit.event.inventory.InventoryDragEvent
import org.bukkit.event.inventory.InventoryOpenEvent
import org.bukkit.event.player.PlayerBucketEmptyEvent
import org.bukkit.event.player.PlayerBucketFillEvent
import org.bukkit.event.player.PlayerHarvestBlockEvent
import org.bukkit.event.player.PlayerInteractEvent
import org.bukkit.inventory.DoubleChestInventory
import org.bukkit.inventory.Inventory
import java.util.UUID

/** Track the affected block rather than the player's position. There is no movement or hopper listener. */
internal class PlayerBlockActivity(private val touch: (World, Int, Int, UUID?) -> Unit) : Listener {
    private fun sensitive(type: Material) = ContainerEdits.isContainer(type) || SignEdits.isSign(type)

    private fun block(block: Block, actor: UUID?) =
        touch(block.world, block.x, block.z, actor?.takeUnless { sensitive(block.type) })

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun place(event: BlockPlaceEvent) {
        if (!event.canBuild()) return
        if (event is BlockMultiPlaceEvent) {
            for (state in event.replacedBlockStates) {
                block(state.block, event.player.uniqueId.takeUnless { sensitive(state.type) })
            }
        } else block(event.blockPlaced, event.player.uniqueId.takeUnless { sensitive(event.blockReplacedState.type) })
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun destroy(event: BlockBreakEvent) = block(event.block, event.player.uniqueId)

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun pour(event: PlayerBucketEmptyEvent) = block(event.block, event.player.uniqueId)

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun fill(event: PlayerBucketFillEvent) = block(event.block, event.player.uniqueId)

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun sign(event: SignChangeEvent) = block(event.block, null)

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun harvest(event: PlayerHarvestBlockEvent) = block(event.harvestedBlock, event.player.uniqueId)

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun pick(event: PlayerPickBlockEvent) = block(event.block, event.player.uniqueId)

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun use(event: PlayerInteractEvent) {
        if (event.action == Action.RIGHT_CLICK_BLOCK || event.action == Action.LEFT_CLICK_BLOCK) {
            event.clickedBlock?.let { block(it, event.player.uniqueId) }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun open(event: InventoryOpenEvent) = inventory(event.inventory)

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun click(event: InventoryClickEvent) = inventory(event.inventory)

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun drag(event: InventoryDragEvent) = inventory(event.inventory)

    private fun inventory(inventory: Inventory) {
        if (inventory is DoubleChestInventory) {
            holder(inventory.leftSide)
            holder(inventory.rightSide)
        } else holder(inventory)
    }

    private fun holder(inventory: Inventory) {
        val state = inventory.getHolder(false) as? BlockState ?: return
        if (state.isPlaced) touch(state.world, state.x, state.z, null)
    }
}
