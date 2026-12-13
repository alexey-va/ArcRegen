package ru.arc.regen

import ru.arc.persistence.AtomicFileStore
import java.nio.ByteBuffer
import java.nio.file.Path
import java.util.BitSet
import java.util.UUID
import java.util.zip.CRC32C

/** One immutable mask per region. A restart can restore the cursor, never permission to run. */
internal data class QueuePlan(
    val target: UUID,
    val reference: UUID,
    val created: Long,
    val regions: List<SavedRegion>,
    val outside: Int, val lands: Int, val worldGuard: Int, val total: Int,
    val cursor: Int = 0, val changed: Int = 0, val unchanged: Int = 0, val skipped: Int = 0,
    val guardKey: Long = 0,
) {
    val remaining get() = total - changed - unchanged - skipped
    val id get() = created.toString(36)

    fun next(): Int? {
        var index = cursor
        while (index < regions.size * 1024) {
            val base = index / 1024
            val bit = regions[base].present.nextSetBit(index % 1024)
            if (bit >= 0) return base * 1024 + bit
            index = (base + 1) * 1024
        }
        return null
    }

    fun chunk(index: Int): ChunkId {
        val region = regions[index / 1024]
        return ChunkId(target, region.x * 32 + index % 32, region.z * 32 + index % 1024 / 32)
    }

    fun advance(index: Int, result: QueueResult): QueuePlan {
        check(index == next())
        return when (result) {
            QueueResult.CHANGED -> copy(cursor = index + 1, changed = changed + 1)
            QueueResult.UNCHANGED -> copy(cursor = index + 1, unchanged = unchanged + 1)
            QueueResult.SKIPPED -> copy(cursor = index + 1, skipped = skipped + 1)
            QueueResult.HALT -> this
        }
    }
}

internal enum class QueueResult { CHANGED, UNCHANGED, SKIPPED, HALT }

internal fun whollyInside(x: Int, z: Int, cx: Double, cz: Double, size: Double): Boolean {
    val radius = size / 2
    val left = x * 16.0
    val top = z * 16.0
    return left >= cx - radius && left + 16 <= cx + radius && top >= cz - radius && top + 16 <= cz + radius
}

/** Owns the index during filtering. A failed lookup never publishes a partially vetted set. */
internal class QueueFilter(
    private val regions: List<SavedRegion>,
    private val rejection: (Int, Int) -> String?,
) {
    private var region = 0
    private var bit = 0
    private var outside = 0
    private var lands = 0
    private var worldGuard = 0
    private var accepted = 0
    val inspected get() = outside + lands + worldGuard + accepted

    fun step(): Boolean {
        if (region == regions.size) return true
        val r = regions[region]
        val i = r.present.nextSetBit(bit)
        if (i < 0) {
            region++
            bit = 0
            return region == regions.size
        }
        val code = rejection(r.x * 32 + i % 32, r.z * 32 + i / 32)
        when (code) {
            null -> accepted++
            "outside_border" -> outside++
            "lands_claim" -> lands++
            "worldguard_region" -> worldGuard++
            else -> error("Проверка защиты прервана ($code)")
        }
        if (code != null) r.present.clear(i)
        bit = i + 1
        return false
    }

    fun finish(target: UUID, reference: UUID, created: Long): QueuePlan {
        check(region == regions.size)
        return QueuePlan(target, reference, created, regions, outside, lands, worldGuard, accepted)
    }
}

internal fun queueStore(root: Path) = AtomicFileStore(
    root, Path.of("queue.bin"), HEADER + MAX_QUEUE_REGIONS * RECORD.toLong(), ::encodePlan, ::decodePlan,
)

private const val MAGIC = 0x41525131 // ARQ1
private const val HEADER = 4 + 16 * 2 + 8 * 2 + 9 * 4 + 4
private const val RECORD = 8 + 128
private fun ByteArray.checksum() = CRC32C().also { it.update(this, 0, size - 4) }.value.toInt()

internal fun encodePlan(plan: QueuePlan): ByteArray = with(plan) {
    require(regions.size in 1..MAX_QUEUE_REGIONS)
    val b = ByteBuffer.allocate(HEADER + RECORD * regions.size)
    b.putInt(MAGIC)
    for (world in listOf(target, reference)) b.putLong(world.mostSignificantBits).putLong(world.leastSignificantBits)
    b.putLong(created).putLong(guardKey).putInt(regions.size).putInt(outside).putInt(lands).putInt(worldGuard).putInt(total)
        .putInt(cursor).putInt(changed).putInt(unchanged).putInt(skipped)
    for (r in regions) {
        require(r.present.length() <= 1024)
        b.putInt(r.x).putInt(r.z)
        val end = b.position() + 128
        b.put(r.present.toByteArray()).position(end)
    }
    b.putInt(b.array().checksum())
    b.array()
}

internal fun decodePlan(bytes: ByteArray): QueuePlan {
    val b = ByteBuffer.wrap(bytes)
    require(bytes.size >= HEADER && b.int == MAGIC && b.getInt(bytes.size - 4) == bytes.checksum()) {
        "Повреждена очередь восстановления"
    }
    val target = UUID(b.long, b.long)
    val reference = UUID(b.long, b.long)
    val created = b.long
    val guardKey = b.long
    val count = b.int
    require(target != reference && created > 0 && count in 1..MAX_QUEUE_REGIONS && bytes.size == HEADER + RECORD * count)
    fun counter() = b.int.also { require(it in 0..count * 1024) }
    val outside = counter()
    val lands = counter()
    val wg = counter()
    val total = counter()
    val cursor = counter()
    val changed = counter()
    val same = counter()
    val skipped = counter()
    val seen = hashSetOf<Pair<Int, Int>>()
    var before = 0
    val regions = List(count) { index ->
        val x = b.int
        val z = b.int
        require(x in Int.MIN_VALUE / 512..Int.MAX_VALUE / 512 && z in Int.MIN_VALUE / 512..Int.MAX_VALUE / 512)
        require(seen.add(x to z))
        val mask = BitSet.valueOf(ByteArray(128).also { b.get(it) })
        before += mask.get(0, (cursor - index * 1024).coerceIn(0, 1024)).cardinality()
        SavedRegion(x, z, mask)
    }
    require(regions.sumOf { it.present.cardinality() } == total && total + outside + lands + wg <= count * 1024)
    require(changed + same + skipped == before)
    return QueuePlan(target, reference, created, regions, outside, lands, wg, total, cursor, changed, same, skipped, guardKey)
}
