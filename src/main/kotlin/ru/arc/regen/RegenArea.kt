package ru.arc.regen

import java.util.UUID
import java.util.concurrent.TimeUnit

/** Inclusive horizontal coordinates. Conversion to chunk coordinates must floor negative inputs. */
@ConsistentCopyVisibility
internal data class RegenArea private constructor(val x1: Int, val z1: Int, val x2: Int, val z2: Int) {
    init {
        require(listOf(x1, z1, x2, z2).all { it in -EDGE until EDGE }) { "Участок за границей мира" }
    }

    val width = (x2 shr 4) - (x1 shr 4) + 1
    val count = width * ((z2 shr 4) - (z1 shr 4) + 1)
    val label get() = "X=$x1..$x2 Z=$z1..$z2"

    fun chunk(world: UUID, index: Int): ChunkId {
        require(index in 0 until count)
        return ChunkId(world, (x1 shr 4) + index % width, (z1 shr 4) + index / width)
    }

    fun clip(id: ChunkId): Clip {
        val x = id.x * 16
        val z = id.z * 16
        return Clip(maxOf(0, x1 - x), maxOf(0, z1 - z), minOf(15, x2 - x), minOf(15, z2 - z))
    }

    companion object {
        const val MAX_RADIUS = 100
        const val RADIUS_HINT = "Радиус — от 0 до $MAX_RADIUS чанков"
        private const val AREA_LIMIT = 1024
        private const val EDGE = 29_999_984

        fun area(x: Int, z: Int, otherX: Int, otherZ: Int): RegenArea {
            val minX = minOf(x, otherX)
            val minZ = minOf(z, otherZ)
            val maxX = maxOf(x, otherX)
            val maxZ = maxOf(z, otherZ)
            val columns = (maxX shr 4) - (minX shr 4) + 1L
            val rows = (maxZ shr 4) - (minZ shr 4) + 1L
            require(columns * rows <= AREA_LIMIT) { "/arcregen area — до $AREA_LIMIT чанков" }
            return RegenArea(minX, minZ, maxX, maxZ)
        }

        fun chunk(x: Int, z: Int) = grid(x, z, 16)
        fun region(x: Int, z: Int) = grid(x, z, 512)

        /** Whole chunks in the square around the block, including the centre. */
        fun radius(blockX: Int, blockZ: Int, distance: Int): RegenArea {
            require(distance in 0..MAX_RADIUS) { RADIUS_HINT }
            require(blockX in -EDGE until EDGE && blockZ in -EDGE until EDGE) { "Центр за границей мира" }
            val x = blockX shr 4
            val z = blockZ shr 4
            return RegenArea((x - distance) * 16, (z - distance) * 16, (x + distance) * 16 + 15, (z + distance) * 16 + 15)
        }

        private fun grid(x: Int, z: Int, size: Int): RegenArea {
            val limit = EDGE / size
            require(x in -limit until limit && z in -limit until limit) { "Номер за границей мира" }
            return RegenArea(x * size, z * size, x * size + size - 1, z * size + size - 1)
        }
    }
}

data class Clip(val x1: Int = 0, val z1: Int = 0, val x2: Int = 15, val z2: Int = 15) {
    init { require(x1 in 0..x2 && z1 in 0..z2 && x2 <= 15 && z2 <= 15) }
    fun containsCell(x: Int, z: Int) = x >= x1 && z >= z1 && x + 3 <= x2 && z + 3 <= z2
}

internal data class Selection(
    val target: UUID, val source: UUID, val area: RegenArea,
    val force: Boolean = false, val radius: Boolean = false,
) {
    fun contains(id: ChunkId) = (id.world == target || id.world == source) &&
        id.x in (area.x1 shr 4)..(area.x2 shr 4) && id.z in (area.z1 shr 4)..(area.z2 shr 4)
}

/** Keep a digest per approved chunk, never the block and biome snapshots for the whole selection. */
internal class Preview(
    val selection: Selection,
    val approved: Map<ChunkId, String>,
    val owner: String,
    val created: Long = System.nanoTime(),
    val token: String = UUID.randomUUID().toString().replace("-", "").take(12),
    val claims: Map<ChunkId, ClaimStatus> = emptyMap(),
    val overview: String = selection.area.label,
    val repeatCommand: String? = null,
) {
    init {
        require(if (selection.force) claims.keys == approved.keys && claims.values.all { it.rejection == null }
            else claims.isEmpty()) { "Invalid claim verification" }
    }
    val confirm get() = "/arcregen apply $token" + if (selection.force) " --force" else ""
    private val invalid = mutableSetOf<ChunkId>()
    fun touch(id: ChunkId) {
        if (selection.contains(id)) invalid.add(id.copy(world = selection.target))
    }
    fun invalidated(id: ChunkId) = id in invalid

    val recalculateTerrain get() = selection.force && repeatCommand != null

    fun matchesRepeat(sender: String, request: Selection, command: String, now: Long = System.nanoTime()) =
        request == selection && repeatCommand == command && valid(sender, token, now)

    val minutes = if (repeatCommand == null && selection.area.count > 1) 10L else 2L
    fun valid(sender: String, value: String, now: Long = System.nanoTime()) =
        owner == sender && token == value && now - created in 0 until TimeUnit.MINUTES.toNanos(minutes)
}
