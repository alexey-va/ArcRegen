package ru.arc.regen

import org.bukkit.Bukkit
import org.bukkit.Chunk
import org.bukkit.ChunkSnapshot
import org.bukkit.Location
import org.bukkit.World
import org.bukkit.block.Container
import org.bukkit.plugin.java.JavaPlugin
import org.bukkit.util.BoundingBox
import ru.arc.core.BoundedAsyncExecutor
import ru.arc.core.BudgetedTaskQueue
import ru.arc.core.LifecycleTaskScope
import ru.arc.paper.api.ArcBlockProtectionService
import ru.arc.paper.chunk.PaperChunkTicketAcquireResult
import ru.arc.paper.chunk.PaperChunkTicketLease
import ru.arc.paper.chunk.PaperChunkTicketRegistry
import java.security.MessageDigest
import java.util.HexFormat
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.logging.Level

/** Protect the issuing player's body and the surface supporting their feet. */
internal fun BoundingBox.touchesBlock(x: Int, y: Int, z: Int): Boolean =
    minX < x + 1 && maxX > x && minZ < z + 1 && maxZ > z && minY - 0.01 < y + 1 && maxY > y

/** A batch owns one active chunk, including during cancellation and compensation. */
internal class RegenEngine(
    private val plugin: JavaPlugin,
    private val scope: LifecycleTaskScope,
    private val settings: RegenSettings,
    private val terrain: TerrainSources,
    private val references: VanillaReferences,
    private val wilderness: ActivityLedger,
    private val restored: (ChunkId) -> Unit,
) {
    private val guards = ChunkGuards(plugin)
    private val tickets = PaperChunkTicketRegistry(plugin)
    private val worker = BoundedAsyncExecutor("arcregen-compare", capacity = 1)
    private val queue = BudgetedTaskQueue(scope, maximumSteps = 256, maximumNanos = settings.tickNanos, maximumPending = 1)
    private var active: Batch? = null
    private val pending = Confirmations()
    private var closed = false
    val busy get() = active != null
    val manualPending get() = pending.pending
    private var last = "—"

    fun changed(id: ChunkId) {
        pending.touch(id)
        active?.let { batch ->
            if (batch.selection.contains(id)) {
                val target = id.copy(world = batch.selection.target)
                batch.touched.add(target)
                batch.current?.takeIf { it.id == target }?.interrupted = true
            }
        }
    }

    fun status(owner: String): String {
        active?.let { return it.summary(if (it.cancelled) "Остановка" else it.mode) }
        return pending.get(owner)?.let { "Ваша проверка — ${it.overview}" } ?: "Последнее задание — $last"
    }

    fun prompt(owner: String, reply: (String) -> Unit) {
        if (busy) return
        val plan = pending.get(owner) ?: return
        if (plan.selection.force) {
            reply("Опасно! Обход срока и приватов")
            reply("Чанков в привате или буфере — ${plan.claims.values.count { it.claimed }}")
            reply("Постройки и вещи могут исчезнуть")
        }
        if (owner != "console" && owner != "remote-console") reply("Нажмите на команду и подтвердите в чате")
        reply(plan.confirm)
    }

    fun preview(selection: Selection, owner: String, reply: (String) -> Unit) =
        start(Batch(selection, owner, null, reply))

    fun immediate(selection: Selection, owner: String, reply: (String) -> Unit) {
        require(selection.radius && !selection.force) { "--now нельзя сочетать с обходом защиты" }
        start(Batch(selection, owner, null, reply, immediate = true))
    }

    fun apply(owner: String, token: String, force: Boolean, reply: (String) -> Unit) {
        val proof = pending.requirePlan(owner, token, force)
        start(Batch(proof.selection, owner, proof, reply))
    }

    fun cancel(owner: String): String {
        val batch = active
        if (batch == null || batch.owner != owner && owner != "console") {
            check(pending.drop(owner)) { "Нет вашей проверки" }
            return "Подтверждение отменено"
        }
        check(batch.owner == owner || owner == "console") { "Задание другого отправителя" }
        batch.cancelled = true
        batch.current?.interrupt()
        return "Остановка запрошена. Завершённые чанки сохраняются."
    }

    fun automatic(selection: Selection) {
        check(!selection.force && !selection.radius) { "Invalid automatic selection" }
        start(Batch(selection, null, null, { plugin.logger.info(it) }))
    }

    private fun start(batch: Batch) {
        check(!closed && !busy) { "Выполняется другое задание. /arcregen status" }
        batch.checkAuthority()
        if (batch.owner != null) pending.drop(batch.owner)
        if (batch.selection.force && !batch.previewOnly) {
            plugin.logger.info("Force confirmed by ${batch.owner} for ${batch.target.name} ${batch.selection.area.label}, chunks=${batch.total}")
        }
        active = batch
        if (batch.total > 1) batch.reply(if (batch.actor == null) batch.summary(batch.mode) + ". /arcregen status, /arcregen cancel"
            else "${batch.mode} — чанков ${batch.total}")
        batch.next()
    }

    fun checkClaims(world: World, id: ChunkId): String {
        val reason = guards.claimRejection(world, id.x, id.z, settings.claimRadius, settings.requireLands, settings.requireWorldGuard)
        val providers = if (providersReady()) "готовы" else "недоступны"
        val delay = settings.rule(world)?.inactivity ?: 0L
        val activity = if (delay == 0L) "отключён"
            else wilderness.hold(id, delay, System.currentTimeMillis())?.describe() ?: "истёк"
        return "${world.name} чанк ${id.x} ${id.z}, приваты — ${reason ?: "препятствий не найдено"}, " +
            "радиус Lands=${settings.claimRadius}, защиты блоков — $providers, срок защиты — $activity. Остальные проверки выполняет preview."
    }

    private fun providersReady(): Boolean {
        if (settings.blockProviders.isEmpty()) return true
        val services = plugin.server.servicesManager.getRegistrations(ArcBlockProtectionService::class.java)
        return settings.blockProviders.all { name -> services.any { it.plugin.name == name && it.plugin.isEnabled } }
    }

    private inner class Batch(
        val selection: Selection, val owner: String?, val proof: Preview?, val reply: (String) -> Unit,
        immediate: Boolean = false,
    ) {
        val actor = when (owner) {
            null, "console", "remote-console" -> null
            else -> UUID.fromString(owner)
        }
        val ignoredPlayer = actor?.takeIf { selection.force || selection.radius }
        val previewOnly = owner != null && proof == null && !immediate
        fun checkAuthority() {
            if (actor == null) return
            val player = Bukkit.getPlayer(actor)
            check(player != null && player.isOnline && player.mayRestore(selection.force)) {
                "Администратор вышел или потерял доступ"
            }
        }
        val mode = if (previewOnly) "Проверка" else "Восстановление"
        val target = checkNotNull(Bukkit.getWorld(selection.target)) { "Целевой мир не загружен" }
        val source = checkNotNull(Bukkit.getWorld(selection.source)) { "Эталон не загружен" }
        private val keys = proof?.approved?.keys?.toList()
        val total = keys?.size ?: selection.area.count
        private val approved = linkedMapOf<ChunkId, String>()
        private val claims = linkedMapOf<ChunkId, ClaimStatus>()
        val touched = mutableSetOf<ChunkId>()
        private val skips = linkedMapOf<String, Int>()
        var current: Job? = null
        var cancelled = false
        private var done = 0
        private var affected = 0
        private var blocks = 0
        private var biomes = 0
        private var containers = 0
        private var kept = 0
        private var protectedTiles = 0

        fun summary(state: String): String {
            val reasons = if (skips.isEmpty()) "" else skips.entries.joinToString(", ", " (", ")") { "${it.key}=${it.value}" }
            val preserved = if (kept == 0) "" else ", оставлено частей контейнеров=$kept"
            val fixed = if (protectedTiles == 0) "" else ", сохранено служебных блоков=$protectedTiles"
            val forced = if (selection.force) " --force" else ""
            return "$state$forced ${target.name} ${selection.area.label}, проверено=$done/$total, " +
                "чанков с изменениями=$affected, блоков=$blocks, " +
                "заменяемых контейнеров=$containers$preserved$fixed, ячеек биомов=$biomes, пропущено=${skips.values.sum()}$reasons"
        }

        fun next() {
            if (closed || active !== this) return
            if (cancelled || done == total) return finish()
            val id = keys?.get(done) ?: selection.area.chunk(selection.target, done)
            val job = Job(this, id)
            current = job
            job.run { failure ->
                current = null
                if (closed || active !== this) return@run
                done++
                val diff = job.result
                val code = failure?.message
                if (job.written > job.reverted && failure != null) {
                    return@run finish("Частичная запись ${id.x} ${id.z}, записано=${job.written}, отменено=${job.reverted}")
                }
                when {
                    cancelled -> return@run finish()
                    failure != null && code in SKIPS -> skip(checkNotNull(code))
                    failure != null -> {
                        if (failure.cause != null || failure !is IllegalStateException && failure !is IllegalArgumentException) {
                            plugin.logger.log(Level.WARNING, "Regeneration stopped at $id", failure)
                        }
                        return@run finish("${id.x} ${id.z} — ${code ?: failure.javaClass.simpleName}")
                    }
                    diff == null -> return@run finish("Нет результата сравнения")
                    else -> {
                        if (!previewOnly) {
                            if (!selection.force && id !in touched && selection.area.clip(id) == Clip()) restored(id)
                            pending.touch(id)
                        }
                        kept += diff.kept
                        protectedTiles += diff.protectedTiles
                        if (diff.size == 0) skip(when {
                            diff.protectedTiles > 0 -> "block_entity"
                            diff.kept > 0 -> "container_boundary"
                            else -> "unchanged"
                        })
                        else {
                            if (previewOnly) {
                                approved[id] = checkNotNull(job.digest)
                                if (selection.force) claims[id] = checkNotNull(job.allowedClaims)
                            }
                            affected++
                            blocks += diff.blocks.size + diff.containers.size
                            biomes += diff.biomes.size
                            containers += job.containers
                        }
                    }
                }
                if (done == total) finish() else scope.runLater(1L, ::next)
            }
        }

        private fun skip(code: String) { skips[code] = (skips[code] ?: 0) + 1 }

        private fun finish(failure: String? = null) {
            active = null
            val state = when {
                failure != null -> "Ошибка ($failure)"
                cancelled -> "Отменено"
                previewOnly -> "Проверка завершена"
                else -> "Готово"
            }
            if (owner == null && affected == 0 && failure == null && !cancelled) return
            last = summary(state)
            if (failure != null && owner != null) plugin.logger.warning(last)
            if (selection.force && !previewOnly) plugin.logger.info(last)
            if (actor == null || failure != null) reply(last)
            else {
                reply("$state — ${target.name} ($done/$total)")
                reply(selection.area.label)
                reply("Чанков — $affected, блоков — $blocks")
                reply("Контейнеров — $containers, биомов — $biomes")
                if (kept > 0) reply("Сохранено частей контейнеров — $kept")
                if (protectedTiles > 0) reply("Сохранено служебных блоков — $protectedTiles")
                skips.forEach { (code, count) -> reply("${reasonLabel(code)} — $count") }
            }
            if (previewOnly && failure == null && !cancelled && approved.isNotEmpty()) {
                val next = Preview(selection, approved, checkNotNull(owner), claims = claims, overview = last)
                touched.forEach(next::touch)
                pending.save(next)
                reply("Подтвердите за ${next.minutes} мин")
                prompt(owner, reply)
            }
        }
    }

    fun closeAsync(): CompletableFuture<Unit> {
        closed = true
        pending.clear()
        active?.current?.let {
            if (it.written > it.reverted) plugin.logger.warning("Server stopping during restore of ${it.id}, pending changes=${it.written - it.reverted}")
        }
        queue.close()
        active = null
        tickets.close()
        return worker.closeAsync()
    }

    private inner class Job(val batch: Batch, val id: ChunkId) {
        private val target = batch.target
        private val source = batch.source
        private val clip = batch.selection.area.clip(id)
        private val policy = settings.rule(target)
        var allowedClaims: ClaimStatus? = null
            private set
        private val expireContainers = policy?.expireContainers == true && policy.inactivity > 0
        private var preserved: Set<Int>? = null
        private val originals = mutableMapOf<Int, Container>()
        private val inventories = linkedMapOf<Int, ByteArray>()
        var containers = 0
            private set
        private val leases = mutableListOf<PaperChunkTicketLease>()
        private var work: CompletableFuture<Unit>? = null
        var interrupted = false
        var written = 0
        var reverted = 0
        private var stopped: Throwable? = null
        private var undoIndex = -1
        var result: TerrainDiff? = null
        var digest: String? = null
        private var loading: CompletableFuture<Chunk>? = null
        private var destination: Chunk? = null
        private var snapshot: ChunkSnapshot? = null
        private var reference: Chunk? = null
        private var comparing: CompletableFuture<Pair<TerrainDiff, String>>? = null
        private var verified = 0
        private var checkedTick: Int? = null
        private var actorBounds: BoundingBox? = null

        private fun refreshActorBounds() {
            actorBounds = batch.ignoredPlayer?.let { Bukkit.getPlayer(it) }?.takeIf { it.world === target }?.boundingBox
        }

        fun interrupt() {
            interrupted = true
            if (written == 0) work?.cancel(false)
        }

        fun run(finish: (Throwable?) -> Unit) {
            val future = queue.submit({ !closed && active === batch }, ::step)
            work = future
            val timeout = scope.runLater(2400L, ::interrupt)
            future.whenComplete { _, failure ->
                fun complete() {
                    timeout?.cancel()
                    leases.asReversed().forEach { lease ->
                        runCatching { lease.close() }.onFailure { plugin.logger.log(Level.WARNING, "Ticket release failed", it) }
                    }
                    finish(failure ?: stopped)
                }
                if (Bukkit.isPrimaryThread()) complete() else scope.runSync { complete() }
            }
        }
        private fun step(): Boolean {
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
                refreshActorBounds()
                if (Bukkit.getWorld(id.world) !== target || !providersReady() ||
                    guards.rejection(chunk, 0, settings.claimRadius, settings.requireLands, settings.requireWorldGuard,
                        expireContainers, batch.ignoredPlayer, allowedClaims, preserved) != null) return true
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
            check(!interrupted && id !in batch.touched && batch.proof?.invalidated(id) != true) { "activity" }
            check(Bukkit.getWorld(id.world) === target && Bukkit.getWorld(batch.selection.source) === source) { "Мир выгружен" }
            if (destination == null) {
                if (loading == null) {
                    if (settings.boundOnly) {
                        val rule = checkNotNull(settings.rule(target)) { "Мир отсутствует в списке разрешённых" }
                        check(source.matchesWorld(rule.reference)) { "Неверный эталон" }
                    }
                    check(settings.rules.none { source.matchesWorld(it.target) || target.matchesWorld(it.reference) }) {
                        "Запись в эталон запрещена"
                    }
                    references.validate(target, source)
                    terrain.validate(target, source)
                    requestTarget()
                }
                destination = loaded(target) ?: return false
                if (batch.selection.force) preserved = preservedTiles(checkNotNull(destination), expireContainers)
                checkTarget()
                snapshot = checkNotNull(destination).getChunkSnapshot(false, true, false)
                loading = source.getChunkAtAsync(id.x, id.z, true)
                return false
            }
            if (reference == null) {
                reference = loaded(source) ?: return false
                loading = null
                check(source.players.isEmpty()) { "В эталоне есть игроки" }
                val ref = checkNotNull(reference)
                val fixed = if (batch.selection.force) checkNotNull(preserved) + preservedTiles(ref, expireContainers)
                else {
                    check(!hasProtectedTiles(ref, expireContainers)) { "reference_block_entity" }
                    emptySet()
                }
                val a = checkNotNull(snapshot)
                snapshot = null
                val b = checkNotNull(reference).getChunkSnapshot(false, true, false)
                val bottom = target.minHeight
                val top = target.maxHeight
                val window = clip
                val includeContainers = expireContainers
                comparing = worker.submit {
                    val diff = TerrainDiff.compare(a, b, bottom, top, settings, window, includeContainers, fixed)
                    diff to diff.digest()
                }
                return false
            }
            if (result == null) {
                val future = checkNotNull(comparing)
                if (!queue.await(future)) return false
                val (diff, fingerprint) = checkNotNull(future.getNow(null))
                digest = fingerprint
                terrain.validate(target, source)
                result = diff
            }
            val diff = checkNotNull(result)
            val chunk = readyTarget() ?: return false
            if (checkedTick != Bukkit.getCurrentTick()) {
                checkTarget()
                check(checkNotNull(reference).isLoaded) { "Эталон выгружен" }
                checkedTick = Bukkit.getCurrentTick()
            }
            if (verified < diff.size) {
                process(chunk, diff, verified++, false)
                return false
            }
            if (written == 0) {
                if (inventories.isNotEmpty()) {
                    val hash = MessageDigest.getInstance("SHA-256")
                    inventories.values.forEach(hash::update)
                    digest = checkNotNull(digest) + HexFormat.of().formatHex(hash.digest())
                }
                check(batch.proof == null || batch.proof.approved[id] == digest) { "changed_after_preview" }
            }
            if (batch.previewOnly || diff.size == 0) return true
            // A Bukkit plugin ticket promotes a chunk to entity-ticking and can generate neighbours.
            // Only pin the target when the verified changes are actually going to be written.
            if (written == 0) {
                retain(chunk)
                checkTarget()
            }
            // Finish ordinary terrain and biomes first. Never yield between the two
            // halves of a chest or prolong a small inventory write across server ticks.
            if (written < diff.containerStart) {
                process(chunk, diff, written, true)
                written++
            } else {
                do {
                    process(chunk, diff, written, true)
                    written++
                } while (written < diff.size && written - diff.containerStart !in diff.batchEnds)
            }
            if (written != diff.size) return false
            if (diff.biomes.isNotEmpty()) target.refreshChunk(id.x, id.z)
            return true
        }

        private fun requestTarget() {
            checkBorders()
            check(providersReady()) { "block_protection_unavailable" }
            batch.checkAuthority()
            if (batch.selection.force) {
                val current = guards.claimStatus(target, id.x, id.z, settings.claimRadius, settings.requireLands, settings.requireWorldGuard)
                current.rejection?.let { error(it) }
                if (batch.proof != null) check(batch.proof.claims[id] == current) { "claims_changed" }
                check(allowedClaims == null || allowedClaims == current) { "claims_changed" }
                allowedClaims = current
            } else {
                guards.claimRejection(target, id.x, id.z, settings.claimRadius, settings.requireLands, settings.requireWorldGuard)
                    ?.let { error(it) }
                checkInactivity()
            }
            if (batch.owner == null) check(target.isChunkLoaded(id.x, id.z)) { "chunk_unavailable" }
            loading = target.getChunkAtAsync(id.x, id.z, false)
        }

        // A non-ticking read may expire while Paper creates the reference or the worker compares
        // snapshots. Reopen only an existing manual target and recheck all guards before use.
        private fun readyTarget(): Chunk? {
            val chunk = checkNotNull(destination)
            if (loading == null && chunk.isLoaded) return chunk
            check(batch.owner != null && written == 0) { "chunk_unavailable" }
            if (loading == null) requestTarget()
            val fresh = loaded(target) ?: return null
            loading = null
            destination = fresh
            checkedTick = null
            return fresh
        }

        private fun loaded(world: World): Chunk? {
            val future = checkNotNull(loading)
            if (!queue.await(future)) return null
            val chunk = checkNotNull(future.getNow(null)) { "not_generated" }
            check(chunk.world === world && chunk.x == id.x && chunk.z == id.z && chunk.isLoaded) {
                if (world === source) "reference_unavailable" else "chunk_unavailable"
            }
            if (world === source) retain(chunk)
            return chunk
        }

        private fun retain(chunk: Chunk) {
            val acquired = tickets.acquire(chunk)
            check(acquired is PaperChunkTicketAcquireResult.Acquired) { "Не удалось удержать чанк" }
            leases.add(acquired.lease)
        }

        private fun checkBorders() {
            for (world in listOf(target, source)) {
                val border = world.worldBorder
                for (offset in listOf(0.5, 15.5)) {
                    check(border.isInside(Location(world, id.x * 16 + offset, 0.0, id.z * 16 + offset))) { "outside_border" }
                }
            }
        }

        private fun checkInactivity() {
            wilderness.hold(id, policy?.inactivity ?: 0, System.currentTimeMillis())?.let { error(it.code) }
        }

        private fun checkTarget() {
            batch.checkAuthority()
            refreshActorBounds()
            checkBorders()
            check(source.players.isEmpty()) { "В эталоне есть игроки" }
            check(providersReady()) { "block_protection_unavailable" }
            guards.rejection(checkNotNull(destination), settings.playerRadius, settings.claimRadius, settings.requireLands,
                settings.requireWorldGuard, expireContainers, batch.ignoredPlayer, allowedClaims, preserved)?.let { error(it) }
            if (!batch.selection.force) checkInactivity()
        }

        private fun process(chunk: Chunk, diff: TerrainDiff, index: Int, write: Boolean, undo: Boolean = false) {
            if (index < diff.blocks.size || index >= diff.containerStart) {
                val tile = index >= diff.containerStart
                val change = (if (tile) diff.containers[index - diff.containerStart] else diff.blocks[index]).direction(undo)
                val block = chunk.getBlock(change.x, change.y, change.z)
                check(actorBounds?.touchesBlock(block.x, block.y, block.z) != true) { "actor_position" }
                check(block.blockData == change.before) { "changed_during_work" }
                check(!guards.isProtected(target, block.x, block.y, block.z)) { "protected_block" }
                if (!tile) {
                    if (write) block.setBlockData(change.after, false)
                    return
                }
                check(expireContainers) { "container_unavailable" }
                ContainerEdits.check(block, change.after) { x, y, z ->
                    x shr 4 == id.x && z shr 4 == id.z &&
                        (x and 15) in clip.x1..clip.x2 && (z and 15) in clip.z1..clip.z2 &&
                        !guards.isProtected(target, x, y, z)
                }?.let { error(it) }
                if (!write) {
                    ContainerEdits.capture(block)?.let {
                        inventories[index] = ContainerEdits.fingerprint(it)
                        containers++
                    }
                } else if (undo) {
                    ContainerEdits.restore(block, change.after, originals[index])
                } else {
                    val original = ContainerEdits.capture(block)
                    if (original != null) {
                        check(ContainerEdits.fingerprint(original).contentEquals(inventories[index])) { "changed_during_work" }
                        originals[index] = original
                    }
                    ContainerEdits.replace(block, change.after, original)
                }
            } else {
                val change = diff.biomes[index - diff.blocks.size].direction(undo)
                val block = chunk.getBlock(change.x, change.y, change.z)
                check(block.biome.key == change.before.key) { "changed_during_work" }
                for (x in block.x..block.x + 3) for (y in block.y..block.y + 3) for (z in block.z..block.z + 3) {
                    check(!guards.isProtected(target, x, y, z)) { "protected_biome" }
                }
                if (write) block.biome = change.after
            }
        }
    }

    private companion object {
        fun reasonLabel(code: String) = when (code) {
            "lands_claim", "worldguard_region" -> "Приват или его буфер"
            "history_warmup" -> "Ещё нет полной истории"
            "recent_activity" -> "Действует защита по времени"
            "claims_changed" -> "Приваты изменились"
            "activity", "changed_after_preview", "changed_during_work" -> "Изменилось после проверки"
            "player_nearby" -> "Рядом игрок"
            "actor_position" -> "Отойдите от изменяемого блока"
            "unchanged" -> "Совпадает с эталоном"
            "not_generated" -> "Чанк ещё не создан"
            "protected_entity" -> "Защищённые сущности"
            "protected_block", "protected_biome" -> "Защита блоков"
            "block_entity", "reference_block_entity" -> "Блоки с данными"
            "container_boundary" -> "Сундук на границе"
            "container_viewed" -> "Открытый контейнер"
            "container_unavailable" -> "Недоступный контейнер"
            "outside_border" -> "За границей мира"
            "block_change_limit", "biome_change_limit" -> "Превышен лимит изменений"
            else -> "Чанк недоступен"
        }

        val SKIPS = setOf(
            "lands_claim", "worldguard_region", "block_entity", "reference_block_entity",
            "protected_entity", "protected_block", "protected_biome", "player_nearby", "actor_position",
            "activity", "claims_changed", "recent_activity", "history_warmup", "container_boundary", "container_viewed",
            "container_unavailable", "changed_after_preview", "changed_during_work", "outside_border",
            "not_generated", "chunk_unavailable", "reference_unavailable", "block_change_limit", "biome_change_limit",
        )
    }
}
