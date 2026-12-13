package ru.arc.regen

import com.sk89q.worldedit.EditSessionBuilder
import com.sk89q.worldedit.WorldEdit
import com.sk89q.worldedit.bukkit.BukkitAdapter
import com.sk89q.worldedit.math.BlockVector3
import org.bukkit.Bukkit
import org.bukkit.Chunk
import org.bukkit.Material
import org.bukkit.World
import org.bukkit.block.data.BlockData

/**
 * One bounded edit session against an already loaded, ticketed chunk. On the server thread
 * FAWE submits the chunk inline on close. No session escapes the validated write step.
 * Use only WorldEdit's public API and keep its types out of the plugin's entry points.
 */
internal object FaweTerrain {
    // This extension is absent from the WorldEdit compile API. Resolve it once, before
    // accepting work. ArcRegen owns the per-chunk undo, so do not allocate a separate
    // console history and compressor for every session. FAWE retains lighting and heightmaps.
    private val fast = EditSessionBuilder::class.java.getMethod("fastMode", Boolean::class.javaObjectType)

    private fun session(world: World, count: Int) = WorldEdit.getInstance().newEditSessionBuilder()
        .world(BukkitAdapter.adapt(world)).maxBlocks(count).apply { fast.invoke(this, true) }.build()

    fun prepare(world: World) {
        // Resolve the adapter and the lazy state registry at plugin startup. Never write a
        // warm-up block or touch a chunk as part of this compatibility check.
        BukkitAdapter.adapt(Material.STONE.createBlockData())
        session(world, 1).close()
    }

    fun write(chunk: Chunk, changes: List<Change<BlockData>>, start: Int, end: Int) {
        check(Bukkit.isPrimaryThread() && chunk.isLoaded)
        val originX = chunk.x shl 4
        val originZ = chunk.z shl 4
        session(chunk.world, end - start).use { edit ->
            for (index in start until end) {
                val c = changes[index]
                edit.setBlock(BlockVector3.at(originX + c.x, c.y, originZ + c.z), BukkitAdapter.adapt(c.after))
            }
        }
        // A queue limit, an external mask or a failed flush must never be reported as a restore.
        for (index in start until end) {
            val c = changes[index]
            check(chunk.getBlock(c.x, c.y, c.z).blockData == c.after) { "FAWE did not apply the verified batch" }
        }
    }
}
