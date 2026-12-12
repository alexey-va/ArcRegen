package ru.arc.regen

import org.bukkit.Bukkit
import org.bukkit.Chunk
import org.bukkit.Location
import org.bukkit.World
import org.bukkit.plugin.java.JavaPlugin
import ru.arc.core.BoundedAsyncExecutor
import ru.arc.core.BudgetedTaskQueue
import ru.arc.core.LifecycleTaskScope
import ru.arc.paper.chunk.PaperChunkTicketAcquireResult
import ru.arc.paper.chunk.PaperChunkTicketLease
import ru.arc.paper.chunk.PaperChunkTicketRegistry
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.logging.Level

internal data class Selection(val target: ChunkId, val source: UUID) {
    fun contains(id: ChunkId) = id.x == target.x && id.z == target.z && (id.world == target.world || id.world == source)
}

internal data class Preview(
    val selection: Selection,
    val diff: TerrainDiff,
    val owner: String,
    val created: Long = System.nanoTime(),
    val token: String = UUID.randomUUID().toString().take(12),
) {
    fun valid(sender: String, value: String, now: Long = System.nanoTime()) =
        owner == sender && token == value && now - created in 0 until TimeUnit.MINUTES.toNanos(2)
}

/** One operation at a time. Every step except comparing the two snapshots runs on Paper's primary thread. */
internal class RegenEngine(
    private val plugin: JavaPlugin,
    private val scope: LifecycleTaskScope,
    private val settings: RegenSettings,
    private val terrain: TerrainSources,
    private val references: VanillaReferences,
    private val restored: (ChunkId) -> Unit,
) {
    private val guards = ChunkGuards(plugin)
    private val tickets = PaperChunkTicketRegistry(plugin)
    private val worker = BoundedAsyncExecutor("arcregen-compare", capacity = 1)
    private val queue = BudgetedTaskQueue(scope, maximumSteps = 256, maximumNanos = settings.tickNanos, maximumPending = 1)
    private var active: Job? = null
    private var pending: Preview? = null
    private var closed = false
    val busy get() = active != null
    var last = "—"
        private set

    fun changed(id: ChunkId) {
        if (pending?.selection?.contains(id) == true) pending = null
        active?.takeIf { it.selection.contains(id) }?.interrupted = true
    }

    fun preview(selection: Selection, owner: String, reply: (String) -> Unit) {
        start(Job(selection, owner, null), reply)
    }

    fun apply(owner: String, token: String, reply: (String) -> Unit) {
        val proof = checkNotNull(pending?.takeIf { it.valid(owner, token) }) { "Сделайте новый preview" }
        start(Job(proof.selection, owner, proof), reply)
    }

    fun automatic(selection: Selection) {
        start(Job(selection, null, null)) { message ->
            if (message.startsWith("Готово") || message.contains("записано=")) plugin.logger.info(message)
        }
    }

    private fun start(job: Job, reply: (String) -> Unit) {
        check(!closed && !busy) { "Выполняется другое задание" }
        if (job.owner != null || pending?.selection?.target == job.selection.target) pending = null
        active = job
        val work = queue.submit({ !closed && active === job }, job::step)
        work.whenComplete { _, queueFailure ->
            val failure = queueFailure ?: job.stopped
            fun finish() {
                if (active !== job) return
                active = null
                job.leases.asReversed().forEach { lease ->
                    runCatching { lease.close() }.onFailure { plugin.logger.log(Level.WARNING, "Ticket release failed", it) }
                }
                if (closed) return
                val id = job.selection.target
                val where = "${Bukkit.getWorld(id.world)?.key} ${id.x} ${id.z}"
                last = if (failure != null) {
                    if (failure !is IllegalArgumentException && failure !is IllegalStateException || failure.cause != null) {
                        plugin.logger.log(Level.WARNING, "Regeneration stopped at $where", failure)
                    }
                    val progress = if (job.written > 0) ", записано=${job.written}, отменено=${job.reverted}" else ""
                    if (job.written > job.reverted) plugin.logger.warning("Partial restore at $where$progress")
                    "Остановлено $where, ${failure.message ?: failure.javaClass.simpleName}$progress"
                } else {
                    val diff = checkNotNull(job.result)
                    val summary = "$where, блоков=${diff.blocks.size}, ячеек биомов=${diff.biomes.size}"
                    when {
                        job.previewOnly && diff.size > 0 -> {
                            val proof = Preview(job.selection, diff, checkNotNull(job.owner))
                            pending = proof
                            "Проверка $summary. Подтвердить за 2 мин — /arcregen apply ${proof.token}"
                        }
                        job.previewOnly -> "Изменений нет. $summary"
                        else -> {
                            restored(id)
                            "Готово $summary"
                        }
                    }
                }
                reply(last)
            }
            if (Bukkit.isPrimaryThread()) finish() else scope.runSync { finish() }
        }
        // A missing generator callback must not pin a target indefinitely.
        val timeout = scope.runLater(2400L) {
            if (active === job) {
                if (job.written == 0) work.cancel(false) else job.interrupted = true
            }
        }
        work.whenComplete { _, _ -> timeout?.cancel() }
    }

    fun closeAsync(): CompletableFuture<Unit> {
        closed = true
        pending = null
        active?.takeIf { it.written > it.reverted }?.let {
            plugin.logger.warning("Server stopping during restore of ${it.selection.target}, pending changes=${it.written - it.reverted}")
        }
        queue.close()
        tickets.close()
        return worker.closeAsync()
    }

    private inner class Job(val selection: Selection, val owner: String?, val proof: Preview?) {
        val previewOnly = owner != null && proof == null
        val leases = mutableListOf<PaperChunkTicketLease>()
        var interrupted = false
        var written = 0
        var reverted = 0
        var stopped: Throwable? = null
        private var undoIndex = -1
        var result: TerrainDiff? = null
        private val id = selection.target
        private val target = checkNotNull(Bukkit.getWorld(id.world)) { "Целевой мир не загружен" }
        private val source = checkNotNull(Bukkit.getWorld(selection.source)) { "Эталон не загружен" }
        private var loading: CompletableFuture<Chunk>? = null
        private var destination: Chunk? = null
        private var reference: Chunk? = null
        private var comparing: CompletableFuture<TerrainDiff>? = null
        private var verified = 0
        private var checkedTick: Int? = null

        fun step(): Boolean {
            if (stopped != null) return undoStep()
            return try {
                forwardStep()
            } catch (failure: Exception) {
                if (written == 0) throw failure
                stopped = failure
                undoIndex = written - 1
                checkedTick = null
                false
            }
        }

        // Compensate in reverse order, never overwriting edits or bypassing a newly acquired protection.
        private fun undoStep(): Boolean {
            val chunk = checkNotNull(destination)
            if (checkedTick != Bukkit.getCurrentTick()) {
                if (Bukkit.getWorld(id.world) !== target || guards.rejection(chunk, 0, settings.claimRadius) != null) return true
                checkedTick = Bukkit.getCurrentTick()
            }
            val diff = checkNotNull(result)
            if (protectionRead(false) {
                    process(chunk, diff, undoIndex, write = true, undo = true)
                    true
                }) reverted++
            if (--undoIndex >= 0) return false
            if (diff.biomes.isNotEmpty()) target.refreshChunk(id.x, id.z)
            return true
        }

        private fun forwardStep(): Boolean {
            check(!interrupted) { "Обнаружена активность игрока" }
            check(Bukkit.getWorld(id.world) === target && Bukkit.getWorld(selection.source) === source) { "Мир выгружен" }
            if (destination == null) {
                if (loading == null) {
                    check(id.x in -1874998..1874998 && id.z in -1874998..1874998) { "Координаты вне мира" }
                    check(settings.rule(source) == null && settings.rules.none { it.reference == target.name || it.reference == target.key.toString() }) {
                        "Запись в эталон запрещена"
                    }
                    references.validate(target, source)
                    terrain.validate(target, source)
                    checkBorders()
                    if (owner == null) check(target.isChunkLoaded(id.x, id.z)) { "chunk_unavailable" }
                    loading = target.getChunkAtAsync(id.x, id.z, false)
                }
                destination = loaded(target) ?: return false
                checkTarget()
                loading = source.getChunkAtAsync(id.x, id.z, true)
                return false
            }
            val chunk = checkNotNull(destination)
            if (reference == null) {
                reference = loaded(source) ?: return false
                checkTarget()
                check(!hasProtectedTiles(checkNotNull(reference))) { "reference_block_entity" }
                val a = chunk.getChunkSnapshot(false, true, false)
                val b = checkNotNull(reference).getChunkSnapshot(false, true, false)
                val bottom = target.minHeight
                val top = target.maxHeight
                comparing = worker.submit { TerrainDiff.compare(a, b, bottom, top, settings) }
                return false
            }
            if (result == null) {
                val future = checkNotNull(comparing)
                if (!queue.await(future)) return false
                val diff = checkNotNull(future.getNow(null))
                check(proof == null || proof.diff == diff) { "Чанк изменился. Повторите preview" }
                terrain.validate(target, source)
                result = diff
            }
            val diff = checkNotNull(result)
            if (checkedTick != Bukkit.getCurrentTick()) {
                checkTarget()
                check(checkNotNull(reference).isLoaded) { "Эталон выгружен" }
                checkedTick = Bukkit.getCurrentTick()
            }
            if (verified < diff.size) {
                process(chunk, diff, verified++, false)
                return false
            }
            if (previewOnly || diff.size == 0) return true
            process(chunk, diff, written, true)
            written++
            if (written != diff.size) return false
            if (diff.biomes.isNotEmpty()) target.refreshChunk(id.x, id.z)
            return true
        }

        private fun loaded(world: World): Chunk? {
            val future = checkNotNull(loading)
            if (!queue.await(future)) return null
            val chunk = checkNotNull(future.getNow(null)) { "Чанк не сгенерирован" }
            check(chunk.world === world && chunk.x == id.x && chunk.z == id.z && chunk.isLoaded) { "chunk_unavailable" }
            val acquired = tickets.acquire(chunk)
            check(acquired is PaperChunkTicketAcquireResult.Acquired) { "Не удалось удержать чанк" }
            leases.add(acquired.lease)
            return chunk
        }

        private fun checkBorders() {
            for (world in listOf(target, source)) {
                val border = world.worldBorder
                for (offset in listOf(0.5, 15.5)) {
                    check(border.isInside(Location(world, id.x * 16 + offset, 0.0, id.z * 16 + offset))) { "За границей мира" }
                }
            }
        }

        private fun checkTarget() {
            checkBorders()
            check(source.players.isEmpty()) { "В эталоне есть игроки" }
            guards.rejection(checkNotNull(destination), settings.playerRadius, settings.claimRadius)?.let { error(it) }
        }

        private fun process(chunk: Chunk, diff: TerrainDiff, index: Int, write: Boolean, undo: Boolean = false) {
            if (index < diff.blocks.size) {
                val change = diff.blocks[index].direction(undo)
                val block = chunk.getBlock(change.x, change.y, change.z)
                check(block.blockData == change.before) { "Блок изменился" }
                check(!guards.isProtected(target, block.x, block.y, block.z)) { "protected_block" }
                if (write) block.setBlockData(change.after, false)
            } else {
                val change = diff.biomes[index - diff.blocks.size].direction(undo)
                val block = chunk.getBlock(change.x, change.y, change.z)
                check(block.biome.key == change.before.key) { "Биом изменился" }
                for (x in block.x..block.x + 3) for (y in block.y..block.y + 3) for (z in block.z..block.z + 3) {
                    check(!guards.isProtected(target, x, y, z)) { "protected_biome" }
                }
                if (write) block.biome = change.after
            }
        }
    }
}
