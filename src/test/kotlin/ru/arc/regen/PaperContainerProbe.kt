package ru.arc.regen

import org.bukkit.Material
import org.bukkit.block.Barrel
import org.bukkit.event.EventHandler
import org.bukkit.event.Listener
import org.bukkit.event.entity.ItemSpawnEvent
import org.bukkit.inventory.ItemStack
import org.bukkit.plugin.java.JavaPlugin

/** Loaded only by the disposable server. Exercises CraftBlockState on a real tile entity. */
class PaperContainerProbe : JavaPlugin(), Listener {
    private var dropped = 0

    @EventHandler
    fun onDrop(event: ItemSpawnEvent) {
        if (event.entity.itemStack.type == Material.DIAMOND) dropped += event.entity.itemStack.amount
    }

    override fun onEnable() {
        check(java.lang.Boolean.getBoolean("arcregen.containerProbe"))
        val world = checkNotNull(server.getWorld("regen-probe"))
        server.pluginManager.registerEvents(this, this)
        server.scheduler.runTask(this, Runnable {
            try {
                check(server.minecraftVersion == "26.3")
                check(server.pluginManager.isPluginEnabled("ArcRegen"))
                val provider = checkNotNull(server.pluginManager.getPlugin("CoreProtect"))
                val history = BlockHistory.connect(provider, logger)
                check(history.ready)
                val block = world.getBlockAt(8, 70, 8)
                check(block.type.isAir)
                // Prove the drop listener sees real entities before testing that none leak.
                val control = world.dropItem(block.location, ItemStack.of(Material.DIAMOND))
                check(dropped == 1)
                control.remove()
                dropped = 0

                block.setType(Material.BARREL, false)
                val original = block.blockData
                val diamonds = ItemStack.of(Material.DIAMOND, 3)
                (block.state as Barrel).inventory.setItem(7, diamonds)
                val snapshot = checkNotNull(ContainerEdits.capture(block))
                check(snapshot.snapshotInventory.getItem(7) == diamonds)

                val remove = Change(block.x, block.y, block.z, original, Material.AIR.createBlockData())
                val edit = ClaimsTile.capture(block, remove, null)
                edit.apply(block, history)
                check(block.type.isAir && dropped == 0) { "Claim removal spilled $dropped diamonds" }
                edit.undo(block, history)
                check(history.ready) { history.status() }
                check((block.state as Barrel).inventory.contents.filterNotNull() == listOf(diamonds))
                check((block.state as Barrel).inventory.getItem(7) == diamonds)

                ContainerEdits.replace(block, remove.after, snapshot, server.minecraftVersion)
                check(block.type.isAir && dropped == 0) { "Removal spilled $dropped diamonds" }
                ContainerEdits.restore(block, original, snapshot)
                check((block.state as Barrel).inventory.contents.filterNotNull() == listOf(diamonds))
                check((block.state as Barrel).inventory.getItem(7) == diamonds)

                // Replacing a barrel by another barrel must not inherit its storage.
                ContainerEdits.replace(block, original, ContainerEdits.capture(block), server.minecraftVersion)
                val current = (block.state as Barrel).inventory
                check(current.isEmpty && dropped == 0) { "Replacement duplicated or spilled the previous contents" }
                val emerald = ItemStack.of(Material.EMERALD)
                current.setItem(2, emerald)
                val conflict = runCatching { ContainerEdits.restore(block, original, snapshot) }.exceptionOrNull()
                check(conflict is IllegalStateException && conflict.message == "changed_during_work")
                check((block.state as Barrel).inventory.getItem(2) == emerald)
                check((block.state as Barrel).inventory.contents.filterNotNull() == listOf(emerald))
                logger.info("CONTAINER_PROBE_OK dropped=$dropped restored=3 conflict=preserved")
            } finally {
                server.shutdown()
            }
        })
    }
}
