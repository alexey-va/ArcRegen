package ru.arc.regen

import ru.arc.core.BoundedAsyncExecutor
import ru.arc.persistence.AtomicFileStore
import ru.arc.persistence.CoalescingAsyncWriter
import java.nio.ByteBuffer
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.CompletableFuture

data class ChunkId(val world: UUID, val x: Int, val z: Int)

internal data class ActivityHold(val code: String, val remainingMillis: Long) {
    fun describe(): String {
        val reason = if (code == "recent_activity") "недавнее действие" else "накопление истории"
        val minutes = (remainingMillis - 1) / 60_000 + 1
        return "$reason ($code), осталось ${minutes / 1440} д ${minutes / 60 % 24} ч ${minutes % 60} мин"
    }
}

/**
 * Own all calls on Main. Start with the result of [load] and await [closeAsync]
 * before admitting a new ledger for the same root. Only detached snapshots cross to I/O.
 */
class ActivityLedger(root: Path, private val limit: Int = 100_000) {
    init {
        require(limit in 1..MAX_RECORDS) { "Activity capacity must be between 1 and $MAX_RECORDS" }
    }

    // A flush copies only ordered references. Each touch replaces the whole immutable record.
    internal data class Record(val key: ChunkId, val last: Long)

    @ConsistentCopyVisibility
    data class Snapshot internal constructor(
        internal val clean: Boolean,
        internal val activity: List<Record>,
        internal val coverage: Map<UUID, Long>,
    )

    // Before this instant the absence of an entry is not evidence of inactivity.
    private val coverage = mutableMapOf<UUID, Long>()

    private val entries = LinkedHashMap<ChunkId, Record>()
    private val scanOrder = LinkedHashSet<ChunkId>()
    private val retryAt = mutableMapOf<ChunkId, Long>()
    private val io = BoundedAsyncExecutor("arcregen-activity", capacity = 4)
    private val store by lazy {
        AtomicFileStore(root, Path.of("activity.bin"), MAX_FILE_BYTES, ::encode, ::decode)
    }
    private val writer = CoalescingAsyncWriter<Snapshot> { snapshot ->
        io.submit {
            store.write(snapshot)
            Unit
        }
    }

    private var loading: CompletableFuture<Snapshot>? = null
    private var started = false
    private var dirty = false
    private var saving = CompletableFuture.completedFuture(Unit)
    private var closing: CompletableFuture<Unit>? = null

    val size: Int get() = entries.size

    /** Return the previous shutdown marker, but durably mark this session open before tracking. */
    fun load(): CompletableFuture<Snapshot> {
        check(!started && closing == null) { "Activity ledger cannot load" }
        loading?.let { return it.copy() }
        val loaded = io.submit {
            val previous = store.loadOrNull() ?: Snapshot(true, emptyList(), emptyMap())
            val recovered = if (previous.clean) previous else {
                // Both retained and missing keys may have changed after the last flush.
                val recoveredAt = System.currentTimeMillis()
                Snapshot(false, previous.activity.map { it.copy(last = maxOf(it.last, recoveredAt)) },
                    previous.coverage.mapValues { maxOf(it.value, recoveredAt) })
            }
            store.write(recovered.copy(clean = false))
            recovered
        }
        loading = loaded
        return loaded.copy()
    }

    fun start(saved: Snapshot) {
        check(!started && closing == null) { "Activity ledger cannot start" }
        check(loading?.let { it.isDone && !it.isCompletedExceptionally } == true) { "Load activity first" }
        require(saved.activity.size <= limit) { "Activity exceeds capacity" }
        for (record in saved.activity) {
            entries[record.key] = record
            scanOrder.add(record.key)
        }
        coverage.putAll(saved.coverage)
        loading = null
        started = true
    }

    /** Stop trusting the history of worlds which have ceased to be monitored. */
    fun watch(worlds: Set<UUID>, now: Long) {
        checkRunning()
        if (coverage.keys.retainAll(worlds)) dirty = true
        for (world in worlds) watch(world, now)
    }

    fun watch(world: UUID, now: Long) {
        checkRunning()
        require(now >= 0)
        if (world !in coverage) {
            require(coverage.size < MAX_WORLDS) { "Too many monitored worlds" }
            coverage[world] = now
            dirty = true
        }
    }

    internal fun hold(key: ChunkId, delay: Long, now: Long): ActivityHold? {
        if (delay <= 0) return null
        val since = coverage[key.world] ?: return ActivityHold("history_warmup", delay)
        val last = last(key)
        val recent = last != null && last >= since
        val start = if (recent) checkNotNull(last) else since
        val elapsed = (now - start).coerceAtLeast(0)
        if (elapsed >= delay) return null
        return ActivityHold(if (recent) "recent_activity" else "history_warmup", delay - elapsed)
    }

    fun touch(key: ChunkId, now: Long) {
        checkRunning()
        require(now >= 0) { "Activity timestamp must not be negative" }
        retryAt.remove(key)
        val previous = entries.remove(key)
        entries[key] = Record(key, maxOf(previous?.last ?: now, now))
        if (previous == null) scanOrder.add(key)
        if (entries.size > limit) {
            val (old, time) = entries.firstEntry().value
            // Eviction must never make a recently touched chunk eligible for a manual job.
            coverage.computeIfPresent(old.world) { _, since -> maxOf(since, time) }
            forget(old)
        }
        dirty = true
    }

    fun last(key: ChunkId): Long? = entries[key]?.last

    // The one-time queue may waive old history only. An eviction or an unclean
    // restart can lose post-scan actions, so a newer coverage floor also vetoes it.
    internal fun covers(world: UUID, instant: Long) = coverage[world]?.let { it < instant } == true

    internal fun unchangedSince(key: ChunkId, instant: Long) =
        covers(key.world, instant) && (last(key) ?: -1L) < instant

    fun forget(key: ChunkId) {
        checkRunning()
        if (entries.remove(key) != null) {
            scanOrder.remove(key)
            retryAt.remove(key)
            dirty = true
        }
    }

    /** Expired chunks can stay claimed or busy for a long time. Do not retry every two seconds. */
    internal fun beginAttempt(key: ChunkId, now: Long): Boolean {
        checkRunning()
        if (key !in entries || (retryAt[key] ?: 0) > now) return false
        retryAt[key] = now + 300_000L
        return true
    }

    /** Each tracked key gets a turn even when other keys are touched continuously. */
    fun candidates(limit: Int): Sequence<ChunkId> {
        checkRunning()
        return sequence {
            repeat(limit.coerceIn(0, scanOrder.size)) {
                val key = scanOrder.removeFirst()
                scanOrder.addLast(key)
                yield(key)
            }
        }
    }

    private fun snapshot(clean: Boolean) = Snapshot(clean, entries.values.toTypedArray().asList(), coverage.toMap())

    fun save(): CompletableFuture<Unit> {
        checkRunning()
        if (dirty || saving.isCompletedExceptionally) {
            saving = writer.submit(snapshot(clean = false))
            dirty = false
        }
        return saving.copy()
    }

    fun closeAsync(
        clean: Boolean = true, queueDrain: CompletableFuture<*> = CompletableFuture.completedFuture(Unit),
    ): CompletableFuture<Unit> {
        closing?.let { return it.copy() }
        // Capture on Main. Never attest clean coverage while an old running cursor could outlive a failed pause.
        val captured = if (started) snapshot(clean) else null
        val writes = queueDrain.handle { _, failure ->
            val finalWrite = if (captured == null) CompletableFuture.completedFuture(Unit)
            else writer.submit(if (failure == null) captured else captured.copy(clean = false))
            CompletableFuture.allOf(finalWrite, writer.closeAsync())
        }.thenCompose { it }
        val drained = writes.handle { _, failure -> failure }.thenCompose { failure ->
            io.closeAsync().thenApply {
                if (failure != null) throw failure
            }
        }
        closing = drained
        return drained.copy()
    }

    private fun checkRunning() {
        check(started && closing == null) { "Activity ledger is not running" }
    }

    private fun encode(snapshot: Snapshot): ByteArray {
        val output = ByteBuffer.allocate(HEADER_BYTES + snapshot.coverage.size * WORLD_BYTES + snapshot.activity.size * RECORD_BYTES)
        output.putInt(FORMAT).put(if (snapshot.clean) CLOSED else OPEN).putInt(snapshot.activity.size)
        output.putInt(snapshot.coverage.size)
        snapshot.coverage.forEach { (key, time) ->
            output.putLong(key.mostSignificantBits).putLong(key.leastSignificantBits).putLong(time)
        }
        snapshot.activity.forEach { (key, last) ->
            output.putLong(key.world.mostSignificantBits).putLong(key.world.leastSignificantBits)
                .putInt(key.x).putInt(key.z).putLong(last)
        }
        return output.array()
    }

    private fun decode(bytes: ByteArray): Snapshot {
        val input = ByteBuffer.wrap(bytes)
        require(bytes.size >= OLD_HEADER_BYTES) { "Invalid activity ledger format" }
        val version = input.int
        require(version == OLD_FORMAT || version == FORMAT && bytes.size >= HEADER_BYTES) { "Invalid activity ledger format" }
        val marker = input.get()
        val count = input.int
        require(marker == OPEN || marker == CLOSED) { "Invalid activity session marker" }
        val worldCount = if (version == FORMAT) input.int else 0
        require(count in 0..MAX_RECORDS && worldCount in 0..MAX_WORLDS &&
            input.remaining() == count * RECORD_BYTES + worldCount * WORLD_BYTES) { "Invalid activity record count" }
        val since = mutableMapOf<UUID, Long>()
        repeat(worldCount) {
            val world = UUID(input.long, input.long)
            val time = input.long
            require(time >= 0 && since.put(world, time) == null) { "Invalid world history" }
        }
        val retained = minOf(count, limit)
        repeat(count - retained) {
            val world = UUID(input.long, input.long)
            input.long // X and Z
            val time = input.long
            require(time >= 0) { "Invalid activity record" }
            since.computeIfPresent(world) { _, start -> maxOf(start, time) }
        }
        val seen = HashSet.newHashSet<ChunkId>(retained)
        val activity = ArrayList<Record>(retained)
        repeat(retained) {
            val key = ChunkId(UUID(input.long, input.long), input.int, input.int)
            val last = input.long
            require(last >= 0 && seen.add(key)) { "Invalid activity record" }
            activity.add(Record(key, last))
        }
        return Snapshot(marker == CLOSED, activity, since)
    }

    private companion object {
        const val OLD_FORMAT = 0x41524731
        const val FORMAT = 0x41524732
        const val OPEN: Byte = 0
        const val CLOSED: Byte = 1
        const val OLD_HEADER_BYTES = 9
        const val HEADER_BYTES = OLD_HEADER_BYTES + 4
        const val WORLD_BYTES = 24
        const val MAX_WORLDS = 4096
        const val RECORD_BYTES = 32
        const val MAX_RECORDS = 1_000_000
        const val MAX_FILE_BYTES = HEADER_BYTES + MAX_WORLDS * WORLD_BYTES + MAX_RECORDS * RECORD_BYTES.toLong()
    }
}
