package ru.arc.regen

import org.bukkit.ChunkSnapshot
import org.bukkit.Material
import org.bukkit.block.Biome
import org.bukkit.block.data.BlockData
import org.bukkit.block.data.type.Leaves
import java.security.MessageDigest
import java.util.HexFormat

// Purpur reads an entirely empty section as AIR even when its palette contains CAVE_AIR.
// The last removal can change what reads return for other positions in the same section.
internal fun BlockData.sameState(other: BlockData): Boolean =
    this == other || material.isAir && other.material.isAir

// Vanilla recalculates distance as neighbouring logs and leaves change. Keep decay, hydration,
// player-placed leaves and every other state change in the diff.
internal fun derivedLeafDistance(a: BlockData, b: BlockData): Boolean {
    if (a !is Leaves || b !is Leaves || a.material != b.material || a.isPersistent || b.isPersistent) return false
    if (a.distance == b.distance || a.distance >= a.maximumDistance || b.distance >= b.maximumDistance) return false
    val normalized = a.clone() as Leaves
    normalized.distance = b.distance
    return normalized == b
}

/** Coordinates are local X/Z and absolute Y. Only immutable Paper snapshots cross threads. */
data class Change<T>(val x: Int, val y: Int, val z: Int, val before: T, val after: T) {
    fun direction(undo: Boolean): Change<T> = if (undo) copy(before = after, after = before) else this
}
data class TerrainDiff(
    val blocks: List<Change<BlockData>>,
    val biomes: List<Change<Biome>>,
    val containers: List<Change<BlockData>> = emptyList(),
    val batchEnds: Set<Int> = emptySet(),
    val kept: Int = 0,
    val protectedTiles: Int = 0,
    /** Inventory indices joined to their predecessor by an existing or future chest pair. */
    private val linked: Set<Int> = emptySet(),
) {
    val containerStart get() = blocks.size + biomes.size
    val size get() = containerStart + containers.size

    internal fun protectedAt(index: Int, fixed: Set<Int>): Boolean {
        if (fixed.isEmpty()) return false
        if (index < blocks.size) return blocks[index].let { tileKey(it.x, it.y, it.z) in fixed }
        if (index < containerStart) {
            val cell = biomes[index - blocks.size].let { tileKey(it.x, it.y, it.z) }
            return fixed.any { (it and 0x333.inv()) == cell }
        }
        // A scheduling batch can span independent inventories. Only a connected
        // group of chest halves shares protection and a single undo step.
        for (i in undoStart(index) - containerStart until containers.size) {
            val c = containers[i]
            if (tileKey(c.x, c.y, c.z) in fixed) return true
            if (i + 1 !in linked) break
        }
        return false
    }

    internal fun undoStart(index: Int): Int {
        var start = index
        while (start > containerStart && start - containerStart in linked) start--
        return start
    }

    /** A repeated force command approves terrain in the selected chunks, never a different set of container edits. */
    fun digest(force: Boolean = false): String {
        val hash = MessageDigest.getInstance("SHA-256")
        fun BlockData.canonical() = if (material.isAir) "minecraft:air" else asString
        fun add(kind: Char, change: Change<*>, before: String, after: String) {
            hash.update("$kind ${change.x} ${change.y} ${change.z} $before $after\n".encodeToByteArray())
        }
        if (!force) {
            for (c in blocks) add('B', c, c.before.canonical(), c.after.canonical())
            for (c in biomes) add('M', c, c.before.key.toString(), c.after.key.toString())
        }
        for (c in containers) add('C', c, c.before.canonical(), c.after.canonical())
        return HexFormat.of().formatHex(hash.digest())
    }

    companion object {
        fun compare(
            before: ChunkSnapshot, source: ChunkSnapshot, bottom: Int, top: Int,
            settings: RegenSettings, clip: Clip = Clip(), expireContainers: Boolean = false,
            preserved: Set<Int> = emptySet(), tileTypes: Set<Material> = emptySet(), force: Boolean = false,
            queued: Boolean = false, claimsOnly: Boolean = false,
        ): TerrainDiff {
            require(before.x == source.x && before.z == source.z && bottom < top && bottom % 4 == 0 && top % 4 == 0)
            require(!claimsOnly || (queued && !force && tileTypes.isNotEmpty()))
            val blocks = mutableListOf<Change<BlockData>>()
            val biomes = mutableListOf<Change<Biome>>()
            val containers = mutableListOf<Change<BlockData>>()
            var skipped = 0
            // The low two bits of each coordinate select a block in its 4x4x4 biome cell.
            val fixed = preserved.toMutableSet()
            val states = SnapshotBlocks.open(before, source, bottom, top)
            for (y in bottom until top) for (x in clip.x1..clip.x2) for (z in clip.z1..clip.z2) {
                if (states?.same(x, y, z) == true) continue
                val a = before.getBlockData(x, y, z)
                val b = source.getBlockData(x, y, z)
                if (a.sameState(b) || (queued && derivedLeafDistance(a, b))) continue
                // Paper may have the block (e.g. a bee nest) in the palette before its
                // block entity is materialized. Never let it become a plain terrain edit.
                val key = tileKey(x, y, z)
                val from = a.material
                val to = b.material
                // A confirmed retry can cover the full height. Keep the same tick budget,
                // ticket and reverse-order compensation. All block entities go last, outside FAWE.
                if (claimsOnly) {
                    val changes = if (from in tileTypes || to in tileTypes) containers else blocks
                    changes.add(Change(x, y, z, a, b))
                    continue
                }
                val sign = SignEdits.isSign(from)
                val oldTile = from in tileTypes && !(expireContainers && ContainerEdits.isContainer(from)) && !(force && sign)
                val newTile = to in tileTypes && !(expireContainers && ContainerEdits.isContainer(to))
                // A Lands bell can be absent from the active tile list too. Check the
                // snapshot above storage even when the bell itself has not changed.
                val bell = (from == Material.BARREL || to == Material.BARREL) && y + 1 < top &&
                    (before.getBlockType(x, y + 1, z) == Material.BELL || source.getBlockType(x, y + 1, z) == Material.BELL)
                if (oldTile || newTile || bell || (sign && ContainerEdits.isContainer(to))) {
                    check(force) { if (oldTile || bell) "block_entity" else "reference_block_entity" }
                    fixed.add(key)
                }
                if (key in fixed) {
                    skipped++
                } else {
                    check(!naturalSculk(a.material) && !naturalSculk(b.material)) { "block_entity" }
                    check(blocks.size + containers.size < settings.maxBlocks) { "block_change_limit" }
                    val change = Change(x, y, z, a, b)
                    if (expireContainers && (ContainerEdits.isContainer(a.material) || ContainerEdits.isContainer(b.material))) {
                        containers.add(change)
                    } else blocks.add(change)
                }
            }
            // Biomes may differ even when every block in the cell is identical.
            val fixedCells = fixed.mapTo(mutableSetOf()) { it and 0x333.inv() }
            for (y in bottom until top step 4) for (x in 0..15 step 4) for (z in 0..15 step 4) {
                if (clip.containsCell(x, z) && tileKey(x, y, z) !in fixedCells) {
                    val old = before.getBiome(x, y, z)
                    val fresh = source.getBiome(x, y, z)
                    if (old.key != fresh.key) {
                        // Equal block states bypass the diff above. Only inspect the
                        // 64 positions of a biome cell which would otherwise be changed.
                        if (!claimsOnly && tileTypes.isNotEmpty() && (hasTile(before, x, y, z, tileTypes) || hasTile(source, x, y, z, tileTypes))) continue
                        check(claimsOnly || biomes.size < settings.maxBiomes) { "biome_change_limit" }
                        biomes.add(Change(x, y, z, old, fresh))
                    }
                }
            }
            if (containers.isEmpty()) return TerrainDiff(blocks, biomes, protectedTiles = skipped)
            return planContainers(blocks, biomes, containers, clip, fixed).copy(protectedTiles = skipped)
        }

        private fun hasTile(snapshot: ChunkSnapshot, x: Int, y: Int, z: Int, types: Set<Material>): Boolean {
            for (dx in x..x + 3) for (dy in y..y + 3) for (dz in z..z + 3) {
                if (snapshot.getBlockType(dx, dy, dz) in types) return true
            }
            return false
        }

        // Both existing and future double chests must stay together. A pair straddling a
        // selection (or a chunk) is left alone, without vetoing the rest of the terrain.
        internal fun planContainers(
            blocks: List<Change<BlockData>>, biomes: List<Change<Biome>>,
            tiles: List<Change<BlockData>>, clip: Clip, preserved: Set<Int> = emptySet(),
        ): TerrainDiff {
            val remaining = tiles.associateByTo(linkedMapOf()) { Triple(it.x, it.y, it.z) }
            val ordered = mutableListOf<Change<BlockData>>()
            val ends = mutableSetOf<Int>()
            val linked = mutableSetOf<Int>()
            var batch = 0
            while (remaining.isNotEmpty()) {
                val group = mutableListOf(remaining.remove(remaining.keys.first())!!)
                var index = 0
                var crosses = false
                while (index < group.size) {
                    val tile = group[index++]
                    for (data in listOf(tile.before, tile.after)) {
                        val (x, z) = ContainerEdits.partner(tile.x, tile.z, data) ?: continue
                        if (x !in clip.x1..clip.x2 || z !in clip.z1..clip.z2 || tileKey(x, tile.y, z) in preserved) crosses = true
                        remaining.remove(Triple(x, tile.y, z))?.let(group::add)
                    }
                }
                if (crosses || group.size > BATCH_LIMIT) continue
                if (batch + group.size > BATCH_LIMIT) {
                    ends.add(ordered.size)
                    batch = 0
                }
                for (offset in 1 until group.size) linked.add(ordered.size + offset)
                ordered.addAll(group)
                batch += group.size
            }
            if (ordered.isNotEmpty()) ends.add(ordered.size)
            return TerrainDiff(blocks, biomes, ordered, ends, tiles.size - ordered.size, linked = linked)
        }

        private const val BATCH_LIMIT = 16
    }
}
