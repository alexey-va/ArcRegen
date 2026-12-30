package ru.arc.regen

import org.bukkit.Material
import org.bukkit.NamespacedKey
import org.bukkit.World
import org.bukkit.WorldCreator
import org.bukkit.block.Barrel
import org.bukkit.block.Block
import org.bukkit.block.ChiseledBookshelf
import org.bukkit.block.TileState
import org.bukkit.event.EventHandler
import org.bukkit.event.Listener
import org.bukkit.event.entity.ItemSpawnEvent
import org.bukkit.inventory.ItemStack
import org.bukkit.persistence.PersistentDataType
import org.bukkit.plugin.java.JavaPlugin

/** Loaded only by the disposable server. Exercises CraftBlockState on a real tile entity. */
class PaperContainerProbe : JavaPlugin(), Listener {
    private var dropped = 0

    @EventHandler
    fun onDrop(event: ItemSpawnEvent) {
        if (event.entity.world.name == "probe") dropped += event.entity.itemStack.amount
    }

    override fun onEnable() {
        check(java.lang.Boolean.getBoolean("arc.paperProbe"))
        val world = checkNotNull(server.getWorld("probe"))
        server.pluginManager.registerEvents(this, this)
        server.scheduler.runTask(this, Runnable {
            try {
                check(server.pluginManager.isPluginEnabled("ArcRegen"))
                ClaimsTile.requireSupported()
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

                ContainerEdits.replace(block, remove.after, snapshot)
                check(block.type.isAir && dropped == 0) { "Removal spilled $dropped diamonds" }
                ContainerEdits.restore(block, original, snapshot)
                check((block.state as Barrel).inventory.contents.filterNotNull() == listOf(diamonds))
                check((block.state as Barrel).inventory.getItem(7) == diamonds)

                // Replacing a barrel by another barrel must not inherit its storage.
                ContainerEdits.replace(block, original, ContainerEdits.capture(block))
                val current = (block.state as Barrel).inventory
                check(current.isEmpty && dropped == 0) { "Replacement duplicated or spilled the previous contents" }
                val emerald = ItemStack.of(Material.EMERALD)
                current.setItem(2, emerald)
                val conflict = runCatching { ContainerEdits.restore(block, original, snapshot) }.exceptionOrNull()
                check(conflict is IllegalStateException && conflict.message == "changed_during_work")
                check((block.state as Barrel).inventory.getItem(2) == emerald)
                check((block.state as Barrel).inventory.contents.filterNotNull() == listOf(emerald))
                checkReferenceTiles(world, history)
                check(history.ready) { history.status() }
                check(dropped == 0) { "Tile replacement or undo dropped $dropped items" }
                logger.info("CONTAINER_PROBE_OK dropped=$dropped restored=3 conflict=preserved tiles=verified")
            } finally {
                server.shutdown()
            }
        })
    }

    private fun checkReferenceTiles(world: World, history: BlockHistory) {
        val source = server.worlds.firstOrNull { it !== world }
            ?: checkNotNull(server.createWorld(WorldCreator("probe_reference").generateStructures(false)))
        val key = NamespacedKey(this, "tile_marker")
        fun Block.mark(value: String) {
            val tile = getState(true) as TileState
            tile.persistentDataContainer.set(key, PersistentDataType.STRING, value)
            check(tile.update(true, false))
        }
        fun Block.marker() = (getState(true) as TileState).persistentDataContainer.get(key, PersistentDataType.STRING)
        fun Block.captureFrom(donor: Block) = ClaimsTile.capture(this,
            Change(x and 15, y, z and 15, blockData, donor.blockData), donor.getState(true) as TileState)

        // Cover native properties and NBT on both sides, including the formerly
        // failing sensor/shrieker transition and storage outside the expiry list.
        for ((i, material) in listOf(Material.BARREL, Material.SCULK_SENSOR, Material.CHISELED_BOOKSHELF).withIndex()) {
            val target = world.getBlockAt(9 + i, 70, 8)
            val donor = source.getBlockAt(target.x, target.y, target.z)
            target.setType(material, false)
            donor.setType(Material.SCULK_SHRIEKER, false)
            val diamonds = ItemStack.of(Material.DIAMOND, 5)
            val book = ItemStack.of(Material.BOOK)
            when (val state = target.state) {
                is Barrel -> state.inventory.setItem(3, diamonds)
                is ChiseledBookshelf -> state.inventory.setItem(0, book)
            }
            target.mark("original")
            donor.mark("reference")
            val edit = target.captureFrom(donor)
            edit.apply(target, history)
            check(target.type == donor.type && target.marker() == "reference" && dropped == 0)
            edit.undo(target, history)
            check(target.type == material && target.marker() == "original" && donor.marker() == "reference")
            when (val restored = target.state) {
                is Barrel -> check(restored.inventory.getItem(3) == diamonds)
                is ChiseledBookshelf -> check(restored.inventory.getItem(0) == book)
            }
        }

        // The reference inventory stays in its own world. A later local edit
        // with exactly the same BlockData must still veto compensation.
        val target = world.getBlockAt(12, 70, 8)
        val donor = source.getBlockAt(target.x, target.y, target.z)
        target.setType(Material.STONE, false)
        donor.setType(Material.BARREL, false)
        val item = ItemStack.of(Material.EMERALD, 4)
        (donor.state as Barrel).inventory.setItem(1, item)
        val edit = target.captureFrom(donor)
        edit.apply(target, history)
        val storage = (target.state as Barrel).inventory
        check(storage.isEmpty && (donor.state as Barrel).inventory.getItem(1) == item)
        storage.setItem(2, item)
        val conflict = runCatching { edit.undo(target, history) }.exceptionOrNull()
        check(conflict is IllegalStateException && conflict.message == "changed_during_work")
        check(storage.getItem(2) == item)
        storage.clear()
        edit.undo(target, history)
        check(target.type == Material.STONE && (donor.state as Barrel).inventory.getItem(1) == item)
    }
}
