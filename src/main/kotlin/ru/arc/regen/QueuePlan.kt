package ru.arc.regen

import ru.arc.persistence.AtomicFileStore
import java.nio.ByteBuffer
import java.nio.file.Path
import java.util.BitSet
import java.util.UUID
import java.util.zip.CRC32C

internal enum class QueueMode { PAUSED, NORMAL, CLAIMS_ONLY }

/** The cursor, retry mask and permission to continue share one atomic snapshot. */
internal data class QueuePlan(
    val target: UUID,
    val reference: UUID,
    val created: Long,
    val regions: List<SavedRegion>,
    val outside: Int, val lands: Int, val worldGuard: Int, val total: Int,
    val cursor: Int = 0, val changed: Int = 0, val unchanged: Int = 0, val skipped: Int = 0,
    val guardKey: Long = 0,
    // Same indices as the original masks, always behind cursor. Never mutate a published snapshot.
    val deferred: BitSet = BitSet(), val retryFrom: Int = 0,
    val mode: QueueMode = QueueMode.PAUSED,
) {
    val running get() = mode != QueueMode.PAUSED
    val remaining get() = total - changed - unchanged - skipped
    val id get() = created.toString(36)

    fun matches(targetId: UUID?, referenceId: UUID?, guards: Long) =
        target == targetId && reference == referenceId && guardKey == guards

    fun next(): Int? {
        var index = if (retryFrom == 0) cursor else regions.size * 1024
        while (index < regions.size * 1024) {
            val base = index / 1024
            val bit = regions[base].present.nextSetBit(index % 1024)
            if (bit >= 0) return base * 1024 + bit
            index = (base + 1) * 1024
        }
        return deferred.nextSetBit(retryFrom).takeIf { it >= 0 }
    }

    // A paused retry continues at the saved position. Only an explicit resume after
    // exhausting the retry pass may revisit entries still blocked in that pass.
    fun resumed(): QueuePlan = if (remaining > 0 && next() == null) copy(retryFrom = 0) else this

    fun chunk(index: Int): ChunkId {
        val region = regions[index / 1024]
        return ChunkId(target, region.x * 32 + index % 32, region.z * 32 + index % 1024 / 32)
    }

    /** Read hints from the original mask. Never walk into a retry or advance the cursor. */
    fun following(index: Int, limit: Int): List<ChunkId> {
        if (index < cursor || limit == 0) return emptyList()
        val region = index / 1024
        val mask = regions[region].present
        return buildList {
            var bit = mask.nextSetBit(index % 1024 + 1)
            while (bit >= 0 && size < limit) {
                add(chunk(region * 1024 + bit))
                bit = mask.nextSetBit(bit + 1)
            }
        }
    }

    fun advance(index: Int, result: QueueResult): QueuePlan {
        check(index == next())
        if (result == QueueResult.HALT || result == QueueResult.WAIT_FOR_PLAYER) return this
        val retry = index < cursor
        if (retry && (result == QueueResult.DEFERRED || result == QueueResult.SKIPPED)) {
            return copy(retryFrom = index + 1)
        }
        val pending = if (retry || result == QueueResult.DEFERRED) {
            (deferred.clone() as BitSet).apply { set(index, !retry) }
        } else deferred
        return copy(
            cursor = if (retry) cursor else index + 1,
            changed = changed + if (result == QueueResult.CHANGED) 1 else 0,
            unchanged = unchanged + if (result == QueueResult.UNCHANGED) 1 else 0,
            skipped = skipped + if (result == QueueResult.SKIPPED) 1 else 0,
            deferred = pending, retryFrom = if (retry && !pending.isEmpty) index + 1 else 0,
        )
    }
}

internal enum class QueueResult { CHANGED, UNCHANGED, SKIPPED, DEFERRED, WAIT_FOR_PLAYER, HALT }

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
    root, Path.of("queue.bin"), HEADER + 4L + MAX_QUEUE_REGIONS * (RECORD + 128L), ::encodePlan, ::decodePlan,
)

private const val MAGIC = 0x41525131 // ARQ1
private const val WITH_DEFERRED = 0x41525132 // ARQ2
// Both running formats keep the same checksummed body. ARQ1/2 never grant a start.
private const val RUNNING = 0x41525133 // ARQ3
private const val RUNNING_CLAIMS_ONLY = 0x41525134 // ARQ4
private const val HEADER = 4 + 16 * 2 + 8 * 2 + 9 * 4 + 4
private const val RECORD = 8 + 128
private fun ByteArray.checksum() = CRC32C().also { it.update(this, 0, size - 4) }.value.toInt()

internal fun encodePlan(plan: QueuePlan): ByteArray = with(plan) {
    require(regions.size in 1..MAX_QUEUE_REGIONS)
    val pending = deferred.toByteArray()
    require(pending.isNotEmpty() || retryFrom == 0)
    val extra = if (pending.isEmpty()) 0 else 4 + pending.size
    val b = ByteBuffer.allocate(HEADER + RECORD * regions.size + extra)
    require(!running || remaining > 0 && next() != null)
    b.putInt(when {
        mode == QueueMode.CLAIMS_ONLY -> RUNNING_CLAIMS_ONLY
        running -> RUNNING
        extra == 0 -> MAGIC
        else -> WITH_DEFERRED
    })
    for (world in listOf(target, reference)) b.putLong(world.mostSignificantBits).putLong(world.leastSignificantBits)
    b.putLong(created).putLong(guardKey).putInt(regions.size).putInt(outside).putInt(lands).putInt(worldGuard).putInt(total)
        .putInt(cursor).putInt(changed).putInt(unchanged).putInt(skipped)
    for (r in regions) {
        require(r.present.length() <= 1024)
        b.putInt(r.x).putInt(r.z)
        val end = b.position() + 128
        b.put(r.present.toByteArray()).position(end)
    }
    if (extra != 0) b.putInt(retryFrom).put(pending)
    b.putInt(b.array().checksum())
    b.array()
}

internal fun decodePlan(bytes: ByteArray): QueuePlan {
    val b = ByteBuffer.wrap(bytes)
    require(bytes.size >= HEADER && b.getInt(bytes.size - 4) == bytes.checksum()) {
        "Повреждена очередь восстановления"
    }
    val magic = b.int
    val mode = when (magic) {
        MAGIC, WITH_DEFERRED -> QueueMode.PAUSED
        RUNNING -> QueueMode.NORMAL
        RUNNING_CLAIMS_ONLY -> QueueMode.CLAIMS_ONLY
        else -> throw IllegalArgumentException("Неизвестный формат очереди восстановления")
    }
    val target = UUID(b.long, b.long)
    val reference = UUID(b.long, b.long)
    val created = b.long
    val guardKey = b.long
    val count = b.int
    require(target != reference && created > 0 && count in 1..MAX_QUEUE_REGIONS)
    val extra = bytes.size - HEADER - RECORD * count
    require(if (extra == 0) magic != WITH_DEFERRED else magic != MAGIC && extra in 5..(4 + 128 * count))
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
    val retryFrom = if (extra == 0) 0 else b.int
    val deferred = if (extra == 0) BitSet() else BitSet.valueOf(ByteArray(extra - 4).also { b.get(it) })
    require(extra == 0 || !deferred.isEmpty)
    require(deferred.length() <= cursor && retryFrom in 0..cursor)
    fun present(index: Int) = regions[index / 1024].present[index % 1024]
    require(retryFrom == 0 || (before == total && present(retryFrom - 1)))
    var bit = deferred.nextSetBit(0)
    while (bit >= 0) {
        require(present(bit))
        bit = deferred.nextSetBit(bit + 1)
    }
    require(changed + same + skipped + deferred.cardinality() == before)
    val plan = QueuePlan(target, reference, created, regions, outside, lands, wg, total, cursor, changed, same, skipped,
        guardKey, deferred, retryFrom, mode)
    require(!plan.running || plan.remaining > 0 && plan.next() != null)
    return plan
}
