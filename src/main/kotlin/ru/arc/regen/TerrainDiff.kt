package ru.arc.regen

import org.bukkit.ChunkSnapshot
import org.bukkit.block.Biome
import org.bukkit.block.data.BlockData
import java.security.MessageDigest
import java.util.HexFormat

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
) {
    val containerStart get() = blocks.size + biomes.size
    val size get() = containerStart + containers.size

    /** A repeated force command approves terrain in the selected chunks, never a different set of container edits. */
    fun digest(force: Boolean = false): String {
        val hash = MessageDigest.getInstance("SHA-256")
        fun add(kind: Char, change: Change<*>, before: String, after: String) {
            hash.update("$kind ${change.x} ${change.y} ${change.z} $before $after\n".encodeToByteArray())
        }
        if (!force) {
            for (c in blocks) add('B', c, c.before.asString, c.after.asString)
            for (c in biomes) add('M', c, c.before.key.toString(), c.after.key.toString())
        }
        for (c in containers) add('C', c, c.before.asString, c.after.asString)
        return HexFormat.of().formatHex(hash.digest())
    }

    companion object {
        fun compare(
            before: ChunkSnapshot, source: ChunkSnapshot, bottom: Int, top: Int,
            settings: RegenSettings, clip: Clip = Clip(), expireContainers: Boolean = false,
            preserved: Set<Int> = emptySet(),
        ): TerrainDiff {
            require(before.x == source.x && before.z == source.z && bottom < top && bottom % 4 == 0 && top % 4 == 0)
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
                if (a == b) continue
                // A sign-to-container transition needs both kinds of tile data. Leave it
                // and any future chest partner intact, just like other unsupported edits.
                if (SignEdits.isSign(a.material) && ContainerEdits.isContainer(b.material)) fixed.add(tileKey(x, y, z))
                if (tileKey(x, y, z) in fixed) {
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
                        check(biomes.size < settings.maxBiomes) { "biome_change_limit" }
                        biomes.add(Change(x, y, z, old, fresh))
                    }
                }
            }
            if (containers.isEmpty()) return TerrainDiff(blocks, biomes, protectedTiles = skipped)
            return planContainers(blocks, biomes, containers, clip, fixed).copy(protectedTiles = skipped)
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
                ordered.addAll(group)
                batch += group.size
            }
            if (ordered.isNotEmpty()) ends.add(ordered.size)
            return TerrainDiff(blocks, biomes, ordered, ends, tiles.size - ordered.size)
        }

        private const val BATCH_LIMIT = 16
    }
}
