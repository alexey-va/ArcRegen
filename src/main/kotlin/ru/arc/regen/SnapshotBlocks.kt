package ru.arc.regen

import org.bukkit.ChunkSnapshot
import java.lang.invoke.MethodHandle
import java.lang.invoke.MethodHandles
import java.lang.invoke.MethodType

/**
 * CraftChunkSnapshot.getBlockData clones a CraftBlockData even for air. The two immutable
 * snapshots already contain canonical states. Identity is sufficient to prove equality,
 * never inequality. For an unknown layout we keep using the portable Bukkit comparison.
 * No live chunks, sections or mutable world data are accessed by the worker.
 */
internal class SnapshotBlocks private constructor(
    private val a: Array<*>, private val b: Array<*>, private val bottom: Int, private val get: MethodHandle,
) {
    fun same(x: Int, y: Int, z: Int): Boolean {
        val section = (y - bottom) shr 4
        val left: Any? = get.invokeExact(a[section], x, y and 15, z)
        val right: Any? = get.invokeExact(b[section], x, y and 15, z)
        return left === right
    }

    private class Layout(type: Class<*>) {
        val blocks = type.getDeclaredField("blockIds").apply { isAccessible = true }
        val min = type.getDeclaredField("minHeight").apply { isAccessible = true }
        val get: MethodHandle

        init {
            val palette = blocks.type.componentType
            require(palette.name == "net.minecraft.world.level.chunk.PalettedContainer")
            val signature = MethodType.methodType(Any::class.java, Integer.TYPE, Integer.TYPE, Integer.TYPE)
            get = MethodHandles.publicLookup().findVirtual(palette, "get", signature)
                .asType(signature.insertParameterTypes(0, Any::class.java))
        }
    }

    companion object {
        private val layouts = object : ClassValue<Layout?>() {
            override fun computeValue(type: Class<*>): Layout? {
                if (type.name != "org.bukkit.craftbukkit.CraftChunkSnapshot") return null
                return try { Layout(type) } catch (_: Exception) { null } catch (_: LinkageError) { null }
            }
        }

        fun open(before: ChunkSnapshot, source: ChunkSnapshot, bottom: Int, top: Int): SnapshotBlocks? {
            if (before.javaClass != source.javaClass || bottom and 15 != 0 || top and 15 != 0) return null
            val layout = layouts.get(before.javaClass) ?: return null
            fun read(snapshot: ChunkSnapshot): Array<*>? {
                // CraftChunkSnapshot stores an inclusive maximum (319), Bukkit's top is
                // exclusive (320). Validate coverage by section count and the actual origin.
                if (layout.min.getInt(snapshot) != bottom) return null
                val data = layout.blocks.get(snapshot) as? Array<*> ?: return null
                return data.takeIf { it.size == (top - bottom) / 16 && it.none { section -> section == null } }
            }
            return SnapshotBlocks(read(before) ?: return null, read(source) ?: return null, bottom, layout.get)
        }
    }
}
