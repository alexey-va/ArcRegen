package ru.arc.regen

import io.papermc.paper.block.TileStateInventoryHolder
import org.bukkit.Material
import org.bukkit.block.Block
import org.bukkit.block.BlockState
import org.bukkit.block.BrushableBlock
import org.bukkit.block.Container
import org.bukkit.block.Sign
import org.bukkit.block.TileState
import org.bukkit.block.data.BlockData
import org.bukkit.loot.Lootable

/** One synchronous edit in a ticketed target chunk. Both snapshots belong to the target. */
internal class ClaimsTile private constructor(
    private val change: Change<BlockData>,
    private val before: BlockState,
    private val after: BlockState,
) {
    fun apply(block: Block, history: BlockHistory) = edit(block, history, change, before, after)

    fun undo(block: Block, history: BlockHistory) = edit(block, history, change.direction(true), after, before)

    private fun edit(
        block: Block, history: BlockHistory, direction: Change<BlockData>, from: BlockState, to: BlockState,
    ) {
        check(from.block == block && to.block == block && matches(block, from)) { "changed_during_work" }
        var started = false
        try {
            history.edit(block, direction, from.takeIf { it is Sign || it is Container }) {
                started = true
                write(block, to)
            }
        } catch (failure: Throwable) {
            if (started && (failure is Exception || failure is LinkageError)) {
                // The engine advances its cursor only after this call returns. Repair this
                // position here even if update failed between setting the block and its NBT.
                try {
                    write(block, from)
                } catch (recovery: Throwable) {
                    if (recovery !== failure) failure.addSuppressed(recovery)
                    throw IllegalStateException("Не удалось вернуть блок с данными " +
                        "${block.world.name} ${block.x} ${block.y} ${block.z}", failure)
                }
            }
            throw failure
        }
    }

    private fun write(block: Block, state: BlockState) {
        // On 1.21.11 CraftBlock removes the old tile before replacing a different block
        // type, without drops. A same-type update could otherwise retain inventory data.
        if (state is TileState && block.type == state.type) {
            block.setBlockData(Material.AIR.createBlockData(), false)
            check(block.type.isAir) { "block_write_failed" }
        }
        check(state.update(true, false) && matches(block, state)) { "block_write_failed" }
    }

    private fun matches(block: Block, expected: BlockState): Boolean {
        if (!block.blockData.sameState(expected.blockData)) return false
        if (expected !is TileState) return true
        val actual = block.getState(true)
        // A ticking tile may have changed without changing its BlockData. Never undo over it.
        return actual is TileState && actual.isSnapshot && nbt(actual) == nbt(expected)
    }

    companion object {
        // CraftBlockState.equals ignores tile data and update returns true even if the
        // native tile was missing. Compare detached full tags, including components.
        private val snapshotNbt by lazy {
            Class.forName("org.bukkit.craftbukkit.block.CraftBlockEntityState").getMethod("getSnapshotNBT")
        }

        private fun nbt(state: TileState): Any = checkNotNull(snapshotNbt.invoke(state))

        fun capture(block: Block, change: Change<BlockData>, source: TileState?): ClaimsTile {
            val before = block.getState(true)
            check(before.isPlaced && before.block == block && before.blockData.sameState(change.before) &&
                (block.x and 15) == change.x && block.y == change.y && (block.z and 15) == change.z) {
                "changed_during_work"
            }
            if (before is TileState) {
                check(before.isSnapshot) { "block_entity" }
                nbt(before)
            }
            if (source != null) {
                check(source.isSnapshot && source.isPlaced && source.world !== block.world &&
                    source.x == block.x && source.y == block.y && source.z == block.z &&
                    source.blockData == change.after) { "reference_block_entity" }
            }
            val storage = source is TileStateInventoryHolder || source is BrushableBlock
            val after = if (storage) {
                // Paper can persist Items and LootTable together. Start with empty storage
                // even for an unopened loot chest. Never inspect a live inventory.
                val clean = change.after.createBlockState().copy(block.location)
                if (source is Lootable && source.hasLootTable()) {
                    check(clean is Lootable) { "reference_block_entity" }
                    clean.setLootTable(checkNotNull(source.lootTable), source.seed)
                }
                clean
            } else (source ?: change.after.createBlockState()).copy(block.location)
            check(after.isPlaced && after.block == block && after.blockData == change.after &&
                (after is TileState) == (source != null) && (before is TileState || after is TileState)) {
                "reference_block_entity"
            }
            if (after is TileState) {
                check(after.isSnapshot) { "reference_block_entity" }
                val tag = nbt(after)
                if (source != null && !storage) {
                    check(tag == nbt(source)) { "reference_block_entity" }
                }
            }
            return ClaimsTile(change, before, after)
        }
    }
}
