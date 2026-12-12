package ru.arc.regen

import ru.arc.core.BoundedAsyncExecutor
import ru.arc.persistence.AtomicFileStore
import ru.arc.persistence.CoalescingAsyncWriter
import java.nio.ByteBuffer
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.CompletableFuture

data class ChunkId(val world: UUID, val x: Int, val z: Int)

/**
 * Own all calls on Main. Start with the result of [load] and await [closeAsync]
 * before admitting a new ledger for the same root. Only detached snapshots cross to I/O.
 */
class ActivityLedger(root: Path, private val limit: Int = 100_000) {
    init {
        require(limit in 1..MAX_RECORDS) { "Activity capacity must be between 1 and $MAX_RECORDS" }
    }

    private data class Snapshot(val clean: Boolean, val activity: Map<ChunkId, Long>)

    private val entries = LinkedHashMap<ChunkId, Long>()
    private val scanOrder = LinkedHashSet<ChunkId>()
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

    private var loading: CompletableFuture<Map<ChunkId, Long>>? = null
    private var started = false
    private var dirty = false
    private var saving = CompletableFuture.completedFuture(Unit)
    private var closing: CompletableFuture<Unit>? = null

    val size: Int get() = entries.size

    /** Durably mark an open session before tracking. After a crash, age retained keys from this startup. */
    fun load(): CompletableFuture<Map<ChunkId, Long>> {
        check(!started && closing == null) { "Activity ledger cannot load" }
        loading?.let { return it.copy() }
        val loaded = io.submit {
            val previous = store.loadOrNull()
            val activity = if (previous != null && !previous.clean) {
                val recoveredAt = System.currentTimeMillis()
                previous.activity.mapValues { (_, last) -> maxOf(last, recoveredAt) }
            } else {
                previous?.activity.orEmpty()
            }
            store.write(Snapshot(clean = false, activity)).activity
        }
        loading = loaded
        return loaded.copy()
    }

    fun start(saved: Map<ChunkId, Long>) {
        check(!started && closing == null) { "Activity ledger cannot start" }
        check(loading?.let { it.isDone && !it.isCompletedExceptionally } == true) { "Load activity first" }
        require(saved.size <= limit) { "Activity exceeds capacity" }
        entries.putAll(saved)
        scanOrder.addAll(saved.keys)
        loading = null
        started = true
    }

    fun touch(key: ChunkId, now: Long) {
        checkRunning()
        require(now >= 0) { "Activity timestamp must not be negative" }
        val previous = entries.remove(key)
        entries[key] = maxOf(previous ?: now, now)
        if (previous == null) scanOrder.add(key)
        if (entries.size > limit) forget(entries.firstEntry().key)
        dirty = true
    }

    fun last(key: ChunkId): Long? = entries[key]

    fun forget(key: ChunkId) {
        checkRunning()
        if (entries.remove(key) != null) {
            scanOrder.remove(key)
            dirty = true
        }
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

    fun save(): CompletableFuture<Unit> {
        checkRunning()
        if (dirty || saving.isCompletedExceptionally) {
            saving = writer.submit(Snapshot(clean = false, LinkedHashMap(entries)))
            dirty = false
        }
        return saving.copy()
    }

    fun closeAsync(): CompletableFuture<Unit> {
        closing?.let { return it.copy() }
        val finalWrite = if (started) writer.submit(Snapshot(clean = true, LinkedHashMap(entries)))
        else CompletableFuture.completedFuture(Unit)
        val writes = CompletableFuture.allOf(finalWrite, writer.closeAsync())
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
        val output = ByteBuffer.allocate(HEADER_BYTES + snapshot.activity.size * RECORD_BYTES)
        output.putInt(FORMAT).put(if (snapshot.clean) CLOSED else OPEN).putInt(snapshot.activity.size)
        snapshot.activity.forEach { (key, last) ->
            output.putLong(key.world.mostSignificantBits).putLong(key.world.leastSignificantBits)
                .putInt(key.x).putInt(key.z).putLong(last)
        }
        return output.array()
    }

    private fun decode(bytes: ByteArray): Snapshot {
        val input = ByteBuffer.wrap(bytes)
        require(bytes.size >= HEADER_BYTES && input.int == FORMAT) { "Invalid activity ledger format" }
        val marker = input.get()
        val count = input.int
        require(marker == OPEN || marker == CLOSED) { "Invalid activity session marker" }
        require(count in 0..MAX_RECORDS && input.remaining() == count * RECORD_BYTES) { "Invalid activity record count" }
        val retained = minOf(count, limit)
        input.position(input.position() + (count - retained) * RECORD_BYTES)
        val activity = LinkedHashMap<ChunkId, Long>(retained)
        repeat(retained) {
            val key = ChunkId(UUID(input.long, input.long), input.int, input.int)
            val last = input.long
            require(last >= 0 && activity.put(key, last) == null) { "Invalid activity record" }
        }
        return Snapshot(marker == CLOSED, activity)
    }

    private companion object {
        const val FORMAT = 0x41524731
        const val OPEN: Byte = 0
        const val CLOSED: Byte = 1
        const val HEADER_BYTES = 9
        const val RECORD_BYTES = 32
        const val MAX_RECORDS = 1_000_000
        const val MAX_FILE_BYTES = HEADER_BYTES + MAX_RECORDS * RECORD_BYTES.toLong()
    }
}
