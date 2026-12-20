package ru.arc.regen

import org.bukkit.Material
import org.bukkit.block.Block
import org.bukkit.block.Chest
import org.bukkit.block.Container
import org.bukkit.block.data.BlockData
import org.bukkit.block.data.type.Chest as ChestData
import org.bukkit.inventory.ItemStack
import org.bukkit.loot.Lootable
import java.security.MessageDigest
import java.util.EnumSet

internal object ContainerEdits {
    private val types = EnumSet.of(
        Material.BARREL, Material.BLAST_FURNACE, Material.BREWING_STAND, Material.CHEST, Material.COPPER_CHEST,
        Material.CRAFTER, Material.DISPENSER, Material.DROPPER, Material.FURNACE, Material.HOPPER, Material.SMOKER,
        Material.TRAPPED_CHEST, Material.SHULKER_BOX,
    ).apply {
        Material.entries.filterTo(this) { it.name.endsWith("_COPPER_CHEST") || it.name.endsWith("_SHULKER_BOX") }
    }

    fun isContainer(material: Material): Boolean = material in types

    // CraftBlock 1.21.11 removes the old tile first. On 26.3 setBlockData(false) still runs
    // preRemoveSideEffects. Paper's own revertPlace(false) also skips those effects (flags 818).
    private val revertPlace by lazy {
        protectionRead(null) {
            Class.forName("org.bukkit.craftbukkit.block.CraftBlockState")
                .getMethod("revertPlace", Boolean::class.javaPrimitiveType)
                .takeIf { it.returnType == Boolean::class.javaPrimitiveType }
        }
    }

    fun supportsExpiry(minecraftVersion: String): Boolean =
        minecraftVersion == "1.21.11" || minecraftVersion == "26.3" && revertPlace != null

    fun check(block: Block, target: BlockData, inClip: (Int, Int, Int) -> Boolean): String? {
        val existing = isContainer(block.type)
        if (!existing && !isContainer(target.material)) return null
        return protectionRead("container_unavailable") {
            if (!inClip(block.x, block.y, block.z)) return "container_boundary"
            if (existing && hasViewers(block)) return "container_viewed"
            partnerRejection(block, block.blockData, inClip) ?: partnerRejection(block, target, inClip)
        }
    }

    fun capture(block: Block): Container? =
        if (isContainer(block.type)) container(block, snapshot = true) else null

    // Never open a world inventory or generate loot for the sake of a preview.
    fun fingerprint(snapshot: Container): ByteArray {
        check(snapshot.isSnapshot) { "container_unavailable" }
        val payload = if (snapshot is Lootable && snapshot.hasLootTable()) {
            "loot ${snapshot.lootTable?.key} ${snapshot.seed}".encodeToByteArray()
        } else ItemStack.serializeItemsAsBytes(snapshot.snapshotInventory.contents)
        return MessageDigest.getInstance("SHA-256").digest(payload)
    }

    fun clearWithoutDrops(block: Block) {
        val air = Material.AIR.createBlockData().createBlockState().copy(block.location)
        check(air.isPlaced && air.block == block && air.type == Material.AIR &&
            checkNotNull(revertPlace).invoke(air, false) == true && block.type == Material.AIR) {
            "container_unavailable"
        }
    }

    fun replace(block: Block, target: BlockData, snapshot: Container?, minecraftVersion: String) {
        check(supportsExpiry(minecraftVersion)) { "container_unavailable" }
        val original = block.blockData
        check(isContainer(original.material) == (snapshot != null)) { "container_unavailable" }
        checkSnapshot(block, original, snapshot)
        try {
            if (snapshot != null && minecraftVersion == "26.3") {
                clearWithoutDrops(block)
                if (target.material == Material.AIR) return
            } else if (snapshot?.type == target.material) {
                // CraftBukkit preserves the tile when only the BlockData changes.
                write(block, Material.AIR.createBlockData())
            }
            write(block, target)
        } catch (failure: Exception) {
            try {
                if (snapshot != null || block.blockData != original) restoreOriginal(block, original, snapshot)
            } catch (recovery: Exception) {
                failure.addSuppressed(recovery)
            }
            throw failure
        }
    }

    fun restore(block: Block, original: BlockData, snapshot: Container?) {
        check(isContainer(original.material) == (snapshot != null)) { "container_unavailable" }
        checkSnapshot(block, original, snapshot)
        capture(block)?.let { current ->
            // Inspect the detached storage, without unpacking any world loot.
            check((current as? Lootable)?.hasLootTable() != true && current.snapshotInventory.isEmpty &&
                current.persistentDataContainer.isEmpty && !current.isLocked && current.customName() == null) {
                "changed_during_work"
            }
        }
        restoreOriginal(block, original, snapshot)
    }

    fun partner(x: Int, z: Int, data: BlockData): Pair<Int, Int>? {
        if (data !is ChestData || data.type == ChestData.Type.SINGLE) return null
        val turn = if (data.type == ChestData.Type.LEFT) 1 else -1
        return (x - turn * data.facing.modZ) to (z + turn * data.facing.modX)
    }

    private fun partnerRejection(block: Block, data: BlockData, inClip: (Int, Int, Int) -> Boolean): String? {
        val (x, z) = partner(block.x, block.z, data) ?: return null
        val y = block.y
        if (x shr 4 != block.x shr 4 || z shr 4 != block.z shr 4 || !inClip(x, y, z)) return "container_boundary"
        val partner = block.world.getBlockAt(x, y, z)
        return if (isContainer(partner.type) && hasViewers(partner)) "container_viewed" else null
    }

    private fun hasViewers(block: Block): Boolean {
        val state = container(block, snapshot = false)
        // A chest's block inventory sees only this half and never looks up an unloaded neighbour.
        val inventory = if (state is Chest) state.blockInventory else state.inventory
        return inventory.viewers.isNotEmpty()
    }

    private fun container(block: Block, snapshot: Boolean): Container {
        val state = block.getState(snapshot)
        check(state is Container && state.isPlaced) { "container_unavailable" }
        return state
    }

    private fun checkSnapshot(block: Block, original: BlockData, snapshot: Container?) {
        check(snapshot == null || snapshot.block == block && snapshot.blockData == original) { "container_unavailable" }
    }

    private fun restoreOriginal(block: Block, original: BlockData, snapshot: Container?) {
        if (snapshot == null) {
            write(block, original)
        } else {
            check(snapshot.update(true, false) && block.blockData == original) { "container_unavailable" }
            container(block, snapshot = false)
        }
    }

    private fun write(block: Block, data: BlockData) {
        block.setBlockData(data, false)
        check(block.blockData.sameState(data)) { "container_unavailable" }
    }
}
