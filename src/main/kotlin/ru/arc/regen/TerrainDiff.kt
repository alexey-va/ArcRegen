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
data class TerrainDiff(val blocks: List<Change<BlockData>>, val biomes: List<Change<Biome>>) {
    val size get() = blocks.size + biomes.size

    /** Evaluated on the comparison worker. Include both ends and all properties of each change. */
    fun digest(): String {
        val hash = MessageDigest.getInstance("SHA-256")
        fun add(kind: Char, change: Change<*>, before: String, after: String) {
            hash.update("$kind ${change.x} ${change.y} ${change.z} $before $after\n".encodeToByteArray())
        }
        for (c in blocks) add('B', c, c.before.asString, c.after.asString)
        for (c in biomes) add('M', c, c.before.key.toString(), c.after.key.toString())
        return HexFormat.of().formatHex(hash.digest())
    }

    companion object {
        fun compare(before: ChunkSnapshot, source: ChunkSnapshot, bottom: Int, top: Int, settings: RegenSettings, clip: Clip = Clip()): TerrainDiff {
            require(before.x == source.x && before.z == source.z && bottom < top && bottom % 4 == 0 && top % 4 == 0)
            val blocks = mutableListOf<Change<BlockData>>()
            val biomes = mutableListOf<Change<Biome>>()
            for (y in bottom until top) for (x in clip.x1..clip.x2) for (z in clip.z1..clip.z2) {
                val a = before.getBlockData(x, y, z)
                val b = source.getBlockData(x, y, z)
                if (a != b) {
                    check(!naturalSculk(a.material) && !naturalSculk(b.material)) { "block_entity" }
                    check(blocks.size < settings.maxBlocks) { "block_change_limit" }
                    blocks.add(Change(x, y, z, a, b))
                }
                if ((x or y or z) and 3 == 0 && clip.containsCell(x, z)) {
                    val old = before.getBiome(x, y, z)
                    val fresh = source.getBiome(x, y, z)
                    if (old.key != fresh.key) {
                        check(biomes.size < settings.maxBiomes) { "biome_change_limit" }
                        biomes.add(Change(x, y, z, old, fresh))
                    }
                }
            }
            return TerrainDiff(blocks, biomes)
        }
    }
}
