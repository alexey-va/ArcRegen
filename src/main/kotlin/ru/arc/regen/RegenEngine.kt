package ru.arc.regen

import org.bukkit.Bukkit
import org.bukkit.Chunk
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.World
import org.bukkit.block.Container
import org.bukkit.block.Sign
import org.bukkit.block.TileState
import org.bukkit.block.data.BlockData
import org.bukkit.entity.EntityType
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
    private val history: BlockHistory? = openHistory(plugin),
) {
    private val guards = ChunkGuards(plugin)
    val blockProviders = BlockProviders(plugin.server, settings.blockProviders)
    val historyHealthy get() = history?.healthy == true
    val writeBlocker get() = when {
        history?.ready != true -> HISTORY_UNAVAILABLE
        history.congested -> HISTORY_BUSY
        else -> null
    }
    private val tickets = PaperChunkTicketRegistry(plugin)
    private val worker = BoundedAsyncExecutor("arcregen-compare", capacity = 1)
    // A verification step can be a single cheap read. Let the tick budget, not a
    // 256-position ceiling, pace large diffs. Writes still have their own batch cap.
    private var budgetNanos = settings.tickNanos
    private var queue = nativeQueue(budgetNanos)
    private fun nativeQueue(nanos: Long) =
        BudgetedTaskQueue(scope, maximumSteps = 4096, maximumNanos = nanos, maximumPending = 1)

    // ArcCore fixes the allowance at construction. Only switch between batches, never
    // while a step is parked on a chunk, comparing snapshots, writing or undoing.
    private fun useBudget(nanos: Long) {
        if (budgetNanos == nanos) return
        check(!busy)
        val next = nativeQueue(nanos)
        queue.close()
        queue = next
        budgetNanos = nanos
    }
    // Build on the owning thread. The comparison worker only needs an immutable type lookup.
    private val tileTypes = Material.entries.filterTo(java.util.EnumSet.noneOf(Material::class.java)) {
        !it.name.startsWith("LEGACY_") && it.isBlock && protectionRead(true) { it.createBlockData().createBlockState() is TileState }
    }
    private val fawe = plugin.server.pluginManager.getPlugin("FastAsyncWorldEdit")?.takeIf { it.isEnabled }
        ?.takeIf {
            runCatching {
                Class.forName("com.fastasyncworldedit.core.Fawe", false, javaClass.classLoader)
                FaweTerrain.prepare(plugin.server.worlds.first())
            }.onFailure { error ->
                plugin.logger.log(Level.WARNING, "FAWE unavailable, using Bukkit terrain writes", error)
            }.isSuccess
        }
    private var active: Batch? = null
    // A background batch owns exactly one chunk. Reserve its next turn for a
    // manual request without interrupting writes, undo or the checkpoint.
    private var waiting: Batch? = null
    private val pending = Confirmations()
    private var closed = false
    val busy get() = active != null || waiting != null
    val queueBusy get() = active?.queuedAt != null
    // A shutdown can interrupt compensation before the completion callback reports HALT.
    val queueStopPending get() = active?.let {
        it.queuedAt != null && (it.cancelled || it.current?.rollingBack == true)
    } == true
    val manualPending get() = pending.pending
    val manualBusy get() = active?.owner != null || waiting != null
    fun awaitingConfirmation(id: ChunkId) = pending.protects(id)
    private var last = "—"
    private var lastBrief = "Заданий пока не было"
    private var lastOwner: String? = null

    fun disconnect(player: UUID) {
        pending.drop(player.toString())
        if (waiting?.actor == player) waiting = null
        active?.takeIf { it.actor == player }?.let {
            it.cancelled = true
            it.current?.interrupt()
        }
    }

    fun changed(id: ChunkId, actor: UUID? = null) {
        pending.touch(id, actor)
        waiting?.let { batch ->
            if (batch.selection.contains(id)) batch.touched.add(id.copy(world = batch.selection.target))
        }
        active?.let { batch ->
            if (batch.selection.contains(id)) {
                val target = id.copy(world = batch.selection.target)
                batch.touched.add(target)
                batch.current?.takeIf { it.id == target }?.interrupted = true
            }
        }
    }

    fun status(owner: String): String {
        waiting?.takeIf { it.owner == owner }?.let { return it.waitingStatus() }
        if (queueBusy) return "Идёт фоновое восстановление"
        active?.let { return it.summary(if (it.cancelled) "Остановка" else it.phase) }
        return pending.get(owner)?.let { "Ваша проверка — ${it.overview}" } ?: "Последнее задание — $last"
    }

    fun progress() = active?.progress()

    fun debug() = (history?.status() ?: "CoreProtect=false") +
        ", ${blockProviders.debug()}, FAWE=${fawe?.isEnabled == true}, задание=${progress() ?: "нет"}" +
        " stage=${active?.stage() ?: "idle"}" +
        " manualWaiting=${waiting != null} preloads=${preloads.size} tickBudgetNs=$budgetNanos" +
        " historyBlocker=" + when (writeBlocker) {
            null -> "none"
            HISTORY_BUSY -> "busy"
            else -> "unavailable"
        }

    fun playerStatus(owner: String, background: String?, reply: (String) -> Unit) {
        val batch = active
        val reserved = waiting
        when {
            reserved?.owner == owner -> reply(reserved.waitingStatus())
            batch?.owner == owner -> reply(batch.progress())
            pending.get(owner) != null -> prompt(owner, reply)
            batch?.owner != null -> reply("Другое ручное задание · ${batch.progress()}")
            background != null && lastOwner == owner -> reply("Ваше последнее задание · $lastBrief")
            background == null -> reply(if (batch != null) "Автовосстановление · текущий чанк" else lastBrief)
        }
        if (background != null) reply(background)
    }

    fun prompt(owner: String, reply: (String) -> Unit) {
        if (active?.owner == owner || waiting?.owner == owner) return
        val plan = pending.get(owner) ?: return
        if (history?.ready != true) return reply(HISTORY_UNAVAILABLE)
        if (plan.repeatCommand != null) {
            if (!plan.selection.force) {
                reply("Подходит чанков — ${plan.approved.size}. Повторите ${plan.repeatCommand}")
                return
            }
            val protected = plan.claims.values.count { it.claimed }
            val scope = if (protected == 0) "чанков ${plan.approved.size}" else "под защитой $protected/${plan.approved.size}"
            reply("Опасно! Сброс блоков и вещей · $scope\nПовторите ${plan.repeatCommand}")
            return
        }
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

    fun confirmOrPreview(selection: Selection, owner: String, command: String, reply: (String) -> Unit) {
        require(selection.radius)
        val match = pending.get(owner)?.takeIf { it.matchesRepeat(owner, selection, command) }
        start(Batch(selection, owner, match, reply, repeatCommand = command))
    }

    fun immediate(selection: Selection, owner: String, reply: (String) -> Unit) {
        require(selection.radius && !selection.force) { "--now нельзя сочетать с обходом защиты" }
        start(Batch(selection, owner, null, reply, immediate = true))
    }

    fun apply(owner: String, token: String, force: Boolean, reply: (String) -> Unit) {
        val proof = pending.requirePlan(owner, token, force)
        start(Batch(proof.selection, owner, proof, reply))
    }

    fun cancel(owner: String): String {
        if (waiting?.owner == owner) {
            waiting = null
            pending.drop(owner)
            return "Запрос отменён до начала работы"
        }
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

    fun validateQueue(target: World, source: World) {
        check(Bukkit.getWorld(target.uid) === target && Bukkit.getWorld(source.uid) === source)
        val rule = checkNotNull(settings.rule(target))
        check(settings.managedVanilla && rule.inactivity > 0 && source.matchesWorld(rule.reference))
        check(rule.unclaim == 0L) { "Для разового прохода отключите отдельную очередь снятия приватов" }
        check(providersReady()) { "block_protection_unavailable" }
        references.validate(target, source)
        terrain.validate(target, source)
    }

    fun filterQueue(target: World, source: World, regions: List<SavedRegion>): QueueFilter =
        QueueFilter(regions) { x, z ->
            if (!insideQueueBorder(target, x, z) || !insideQueueBorder(source, x, z)) "outside_border"
            else guards.claimRejection(target, x, z, settings.claimRadius, settings.requireLands, settings.requireWorldGuard)
        }

    fun inspect(filter: QueueFilter): CompletableFuture<Unit> {
        useBudget(settings.tickNanos)
        return queue.submit({ !closed }, filter::step)
    }

    private val preloads = mutableMapOf<ChunkId, CompletableFuture<*>>()

    fun requireClaimsOnlySupport() = ClaimsTile.requireSupported()

    fun queued(
        plan: QueuePlan, index: Int, speed: QueueSpeed, allowedEntities: Set<EntityType>,
        claimsOnly: Boolean = false, complete: (QueueResult) -> Unit,
    ) {
        require(!claimsOnly || (index == plan.next() && allowedEntities.isEmpty()))
        val id = plan.chunk(index)
        val selection = Selection(plan.target, plan.reference, RegenArea.chunk(id.x, id.z))
        val sameBudget = budgetNanos == speed.tickNanos
        start(Batch(selection, null, null, {}, queuedAt = plan.created, speed = speed,
            following = plan.following(index, speed.prefetch), allowedEntities = allowedEntities,
            claimsOnly = claimsOnly, completion = complete))
        // A replacement must wait for the next tick to avoid spending a second allowance.
        if (speed.adaptive && sameBudget) pumpQueue()
    }

    // Both the scheduler and this poll spend the same per-tick allowance. Never run two writers.
    fun pumpQueue() {
        if (active?.speed?.adaptive == true) queue.drainAvailable { Bukkit.getCurrentTick().toLong() }
    }

    fun pauseQueue() {
        active?.takeIf { it.queuedAt != null }?.let {
            it.cancelled = true
            it.current?.interrupt()
        }
    }

    private fun insideQueueBorder(world: World, x: Int, z: Int): Boolean {
        val border = world.worldBorder
        val center = border.center
        return whollyInside(x, z, center.x, center.z, border.size)
    }

    private fun start(batch: Batch) {
        check(!closed) { "ArcRegen останавливается" }
        batch.checkAuthority()
        if (!batch.previewOnly && batch.queuedAt == null) check(history?.ready == true) { HISTORY_UNAVAILABLE }
        if (batch.owner != null && active != null && active?.owner == null && waiting == null) {
            waiting = batch
            batch.reply(batch.waitingStatus())
            return
        }
        check(!busy) {
            when (batch.owner) {
                null -> "Выполняется другое задание"
                waiting?.owner -> "Ваш запрос уже принят. /regen status"
                active?.owner -> "Ваше задание уже выполняется. /regen status"
                else -> "Выполняется другое ручное задание. /regen status"
            }
        }
        useBudget(batch.speed?.tickNanos ?: settings.tickNanos)
        if (batch.owner != null) pending.drop(batch.owner)
        if (batch.selection.force && !batch.previewOnly) {
            plugin.logger.info("Force confirmed by ${batch.owner} for ${batch.target.name} ${batch.selection.area.label}, chunks=${batch.total}")
        }
        active = batch
        if (batch.total > 1 && batch.actor == null) batch.reply(batch.summary(batch.mode) + ". /arcregen status, /arcregen cancel")
        if (batch.actor != null && batch.total > 1) {
            Bukkit.getPlayer(batch.actor)?.sendActionBar(net.kyori.adventure.text.Component.text(batch.progress()))
        }
        batch.next()
    }

    private fun startWaiting() {
        val request = waiting ?: return
        waiting = null
        if (closed) return
        try {
            check(request.proof == null || pending.get(checkNotNull(request.owner)) === request.proof) {
                "Срок подтверждения истёк. Повторите проверку"
            }
            start(request)
        } catch (failure: Exception) {
            if (failure.cause != null) plugin.logger.log(Level.WARNING, "Manual restore could not start", failure)
            request.reply(failure.message ?: "Не удалось запустить восстановление")
        }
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

    private fun providersReady() = blockProviders.ready()

    private inner class Batch(
        val selection: Selection, val owner: String?, val proof: Preview?, val reply: (String) -> Unit,
        immediate: Boolean = false, val repeatCommand: String? = null,
        val queuedAt: Long? = null, val speed: QueueSpeed? = null, val following: List<ChunkId> = emptyList(),
        val allowedEntities: Set<EntityType> = emptySet(),
        val claimsOnly: Boolean = false,
        val completion: ((QueueResult) -> Unit)? = null,
    ) {
        val actor = when (owner) {
            null, "console", "remote-console" -> null
            else -> UUID.fromString(owner)
        }
        val ignoredPlayer = actor?.takeIf { selection.force || selection.radius }
        val previewOnly = owner != null && proof == null && !immediate
        val quickForce = selection.force && repeatCommand != null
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
        // A 201 by 201 selection can cover more than Int.MAX_VALUE blocks.
        private var blocks = 0L
        private var biomes = 0L
        private var containers = 0L
        private var kept = 0L
        private var protectedTiles = 0L

        private var waitingForHistory = false
        val phase get() = if (waitingForHistory) HISTORY_BUSY else mode
        fun stage() = current?.stage() ?: if (waitingForHistory) "waiting_history" else "between_chunks"
        fun progress() = "$phase · проверено $done из $total"

        fun waitingStatus() = "Запрос принят · чанков $total. Начнётся после текущего фонового чанка. /regen cancel"

        private fun brief(state: String): String {
            val reasons = skips.entries.filter { it.key != "unchanged" }.sortedByDescending { it.value }
            val main = when {
                cancelled -> "Остановлено · изменено чанков $affected"
                affected == 0 && reasons.isEmpty() -> "Всё совпадает с эталоном"
                affected == 0 -> "Без изменений"
                else -> "$state · чанков $affected · блоков $blocks" +
                    if (biomes > 0) " · ячеек биома $biomes" else ""
            }
            if (reasons.isEmpty()) return main
            val note = reasons.take(2).joinToString(" · ") { "${reasonLabel(it.key)} — ${it.value}" }
            return "$main. $note" + if (reasons.size > 2) " · ещё ${reasons.drop(2).sumOf { it.value }}" else ""
        }

        fun summary(state: String): String {
            val reasons = if (skips.isEmpty()) "" else skips.entries.joinToString(", ", " (", ")") { "${it.key}=${it.value}" }
            val preserved = if (kept == 0L) "" else ", оставлено частей контейнеров=$kept"
            val fixed = if (protectedTiles == 0L) "" else ", сохранено служебных блоков=$protectedTiles"
            val forced = if (selection.force) " --force" else ""
            return "$state$forced ${target.name} ${selection.area.label}, проверено=$done/$total, " +
                "чанков с изменениями=$affected, блоков=$blocks, " +
                "заменяемых контейнеров=$containers$preserved$fixed, ячеек биомов=$biomes, пропущено=${skips.values.sum()}$reasons"
        }

        // Wait outside Job so there is no chunk ticket, timeout or stale snapshot to retain.
        // Keep ownership and the same index until the consumer is ready for another chunk.
        private fun waitForHistory() {
            waitingForHistory = true
            scope.runLater(1L, ::next)
        }

        fun next() {
            if (closed || active !== this) return
            if (cancelled || done == total) return finish()
            if (waitingForHistory) {
                try {
                    checkAuthority()
                } catch (failure: IllegalStateException) {
                    return finish(failure.message ?: "Нет доступа")
                }
            }
            if (!previewOnly && queuedAt == null) {
                if (history?.ready != true) return finish(HISTORY_UNAVAILABLE)
                if (history.congested) return waitForHistory()
            }
            waitingForHistory = false
            val id = keys?.get(done) ?: selection.area.chunk(selection.target, done)
            val job = Job(this, id)
            current = job
            job.run { failure ->
                current = null
                if (closed || active !== this) return@run
                if (failure == null && job.retryAfterHistory) return@run waitForHistory()
                done++
                val diff = job.result
                val code = failure?.message
                if (claimsOnly && (code in SKIPS || diff != null && diff.kept > 0)) {
                    plugin.logger.info("$CLAIMS_ONLY · чанк ${id.x} ${id.z} · причина=${code ?: "container_boundary"}, " +
                        "сохранено блоков на границе=${diff?.kept ?: 0}")
                }
                val rollback = job.queueRollback
                // A failed history event during undo overrides a recoverable conflict or local veto.
                if ((job.written > 0 || queuedAt != null && failure is ChunkDataFailure) && history?.ready != true) {
                    return@run finish("$HISTORY_UNAVAILABLE. Чанк ${id.x} ${id.z}, записано=${job.written}, отменено=${job.reverted}")
                }
                // A player can enter after admission. Leave the cursor here, including when
                // their arrival also blocked compensation. Re-read all guards and terrain on exit.
                if (claimsOnly && !cancelled && job.waitForPlayer(failure)) {
                    if (job.written > job.reverted) plugin.logger.warning(
                        "$CLAIMS_ONLY · игрок вошёл в чанк ${id.x} ${id.z}, записано=${job.written}, " +
                            "отменено=${job.reverted}, повтор после выхода")
                    return@run finish(outcome = QueueResult.WAIT_FOR_PLAYER)
                }
                if (rollback != null && failure != null && !cancelled && job.canSkipConflict(failure)) {
                    val action = if (claimsOnly) "deferred" else "skipped"
                    plugin.logger.info("Queue $action $id after terrain conflict, written=${job.written}, " +
                        "reverted=${job.reverted}, alreadyOriginal=${rollback.original}, preserved=${rollback.changed}")
                } else if (job.written > job.reverted && failure != null) {
                    if (queuedAt != null && !cancelled && job.canDefer(failure)) {
                        plugin.logger.warning("Queue deferred $id, written=${job.written}, reverted=${job.reverted}, " +
                            "cause=$code, rollback=${job.undoBlocker}")
                        return@run finish(outcome = QueueResult.DEFERRED)
                    }
                    plugin.logger.log(Level.WARNING,
                        "Restore interrupted at $id after ${job.written} edits, reverted=${job.reverted}, " +
                            "rollback=${job.undoBlocker ?: "incomplete"}", failure)
                    return@run finish("Частичная запись ${id.x} ${id.z}, записано=${job.written}, отменено=${job.reverted}")
                }
                when {
                    cancelled -> return@run finish()
                    // Legacy queues can restart at a partially edited chunk without a marker.
                    // Keep it eligible even if the entity is already present on this visit.
                    queuedAt != null && failure is LocalProtection && code == "protected_entity" ->
                        return@run finish(outcome = QueueResult.DEFERRED)
                    retryAfterSkip(claimsOnly, code) -> return@run finish(outcome = QueueResult.DEFERRED)
                    failure != null && code in SKIPS -> skip(checkNotNull(code))
                    queuedAt != null && failure is ChunkDataFailure && job.safelyReverted(failure) -> {
                        plugin.logger.log(Level.WARNING,
                            "Queue deferred ${target.name} ${id.x} ${id.z}, step=${failure.operation}, " +
                                "written=${job.written}, reverted=${job.reverted}", failure)
                        return@run finish(outcome = QueueResult.DEFERRED)
                    }
                    failure != null -> {
                        if (claimsOnly || failure.cause != null || failure !is IllegalStateException && failure !is IllegalArgumentException) {
                            plugin.logger.log(Level.WARNING, "Regeneration stopped at $id", failure)
                        }
                        return@run finish("${id.x} ${id.z} — ${code ?: failure.javaClass.simpleName}")
                    }
                    quickForce && previewOnly -> {
                        approved[id] = checkNotNull(job.digest)
                        claims[id] = checkNotNull(job.allowedClaims)
                    }
                    diff == null -> return@run finish("Нет результата сравнения")
                    else -> {
                        if (!previewOnly) {
                            if (queuedAt == null && !selection.force && id !in touched && selection.area.clip(id) == Clip()) restored(id)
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
                // submit() never runs the next job inline. Share the queue's remaining tick
                // budget instead of inserting two idle scheduler turns between every chunk.
                if (done == total) finish() else next()
            }
        }

        private fun skip(code: String) { skips[code] = (skips[code] ?: 0) + 1 }

        private fun finish(failure: String? = null, outcome: QueueResult? = null) {
            active = null
            // Leave the native drain before changing its tick budget. Until
            // handoff, busy also covers the gap between this job and the next.
            if (waiting != null) scope.runLater(1L, ::startWaiting)
            if (completion != null) {
                if (failure != null) plugin.logger.warning(summary("Очередь остановлена ($failure)"))
                completion.invoke(when {
                    failure != null || cancelled -> QueueResult.HALT
                    outcome != null -> outcome
                    affected > 0 -> QueueResult.CHANGED
                    "unchanged" in skips -> QueueResult.UNCHANGED
                    else -> QueueResult.SKIPPED
                })
                return
            }
            val state = when {
                failure != null -> "Ошибка ($failure)"
                cancelled -> "Отменено"
                previewOnly -> "Проверка завершена"
                else -> "Готово"
            }
            if (owner == null && affected == 0 && failure == null && !cancelled) return
            last = summary(state)
            if (failure != null && owner != null) plugin.logger.warning(last)
            else if (selection.force && !previewOnly) plugin.logger.info(last)
            val confirm = previewOnly && failure == null && !cancelled && approved.isNotEmpty()
            lastBrief = if (failure == null) brief(state) else "Ошибка · $failure"
            lastOwner = owner
            if (actor == null) reply(last)
            else if (!confirm || repeatCommand == null) reply(lastBrief)
            if (confirm) {
                if (history?.ready != true) return reply(HISTORY_UNAVAILABLE)
                val next = Preview(selection, approved, checkNotNull(owner), claims = claims, overview = last, repeatCommand = repeatCommand)
                touched.forEach(next::touch)
                pending.save(next)
                if (repeatCommand == null) reply("Подтвердите за ${next.minutes} мин")
                prompt(owner, reply)
            }
        }
    }

    fun closeAsync(): CompletableFuture<Unit> {
        closed = true
        waiting = null
        pending.clear()
        active?.current?.let {
            if (it.written > it.reverted) plugin.logger.warning("Server stopping during restore of ${it.id}, pending changes=${it.written - it.reverted}")
        }
        queue.close()
        preloads.clear()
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
        private val expireContainers = batch.queuedAt == null && policy?.expireContainers == true && policy.inactivity > 0
        private var preserved: Set<Int>? = null
        private val originals = mutableMapOf<Int, Container>()
        private var referenceTiles: CompletableFuture<Map<Int, TileState>>? = null
        private val tileEdits = mutableMapOf<Int, ClaimsTile>()
        private val signs = mutableMapOf<Int, Sign>()
        private var approval: ForceApproval? = null
        private val inventories = linkedMapOf<Int, ByteArray>()
        var containers = 0
            private set
        private val leases = mutableListOf<PaperChunkTicketLease>()
        private var work: CompletableFuture<Unit>? = null
        var interrupted = false
        var retryAfterHistory = false
            private set
        var written = 0
        var reverted = 0
        var undoBlocker: String? = null
            private set
        private var undoFailed = false
        var queueRollback: QueueRollback? = null
            private set
        private var stopped: Throwable? = null
        val rollingBack get() = stopped != null
        private var undoIndex = -1
        private var undoTiles: Set<Int> = emptySet()
        private var failedBatch = Int.MAX_VALUE
        var result: TerrainDiff? = null
        var digest: String? = null
        private var loading: CompletableFuture<Chunk>? = null
        private var nextHint = 0
        private var destination: Chunk? = null
        private var comparing: CompletableFuture<Pair<TerrainDiff, String>>? = null
        private var verified = 0
        private var checkedTick: Int? = null
        private var actorBounds: BoundingBox? = null

        fun stage() = when {
            rollingBack -> "rollback"
            interrupted -> "interrupted"
            destination == null -> "load_target"
            comparing == null -> "snapshot"
            result == null -> "compare"
            referenceTiles?.isDone == false -> "reference_tiles"
            verified < checkNotNull(result).size -> "verify"
            else -> "write"
        }

        private fun refreshActorBounds() {
            actorBounds = batch.ignoredPlayer?.let { Bukkit.getPlayer(it) }?.takeIf { it.world === target }?.boundingBox
        }

        fun interrupt() {
            interrupted = true
            if (written == 0) work?.cancel(false)
        }

        fun canSkipConflict(failure: Throwable): Boolean =
            queueRollback?.canSkip(failure, written, reverted, undoIndex < 0, undoBlocker != null) == true

        fun canDefer(failure: Throwable): Boolean =
            failure === stopped && canDeferPartial(failure, undoBlocker, undoFailed)

        fun safelyReverted(failure: ChunkDataFailure): Boolean =
            canDeferDataFailure(failure, stopped, written, reverted, undoIndex < 0, undoFailed || undoBlocker != null)

        fun waitForPlayer(failure: Throwable?): Boolean =
            failure is LocalProtection && failure.message in setOf("player_nearby", "activity") && !undoFailed &&
                (written == reverted || failure === stopped && undoBlocker == "player_nearby")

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
            if (rollingBack) return undoStep()
            return try {
                forwardStep()
            } catch (failure: Exception) {
                if (written == 0) throw failure
                if (batch.queuedAt != null && failure is TerrainConflict) queueRollback = QueueRollback(failure)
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
                undoTiles = emptySet()
                val denied = when {
                    Bukkit.getWorld(id.world) !== target -> "world_unloaded"
                    !providersReady() -> "block_protection_unavailable"
                    else -> guards.rejection(chunk, 0, settings.claimRadius, settings.requireLands, settings.requireWorldGuard,
                        expireContainers, batch.ignoredPlayer, allowedClaims, preserved, batch.allowedEntities, batch.claimsOnly) { live ->
                        // A newly protected block can veto its own undo, not unrelated terrain.
                        undoTiles = live
                        true
                    }
                }
                if (denied != null) {
                    undoBlocker = denied
                    return true
                }
                checkedTick = Bukkit.getCurrentTick()
            }
            val diff = checkNotNull(result)
            val start = diff.undoStart(undoIndex)
            do {
                if (diff.protectedAt(undoIndex, undoTiles)) {
                    undoBlocker = "protected_tile"
                } else try {
                    if (undoPosition(chunk, diff)) reverted++
                } catch (failure: Exception) {
                    recordUndoFailure(failure)
                } catch (failure: LinkageError) {
                    recordUndoFailure(failure)
                }
            } while (--undoIndex >= start)
            if (undoIndex >= 0) return false
            if (diff.biomes.isNotEmpty()) target.refreshChunk(id.x, id.z)
            return true
        }

        private fun recordUndoFailure(failure: Throwable) {
            if (undoFailed) return
            undoFailed = true
            undoBlocker = "edit=$undoIndex, ${failure.javaClass.simpleName}"
            plugin.logger.log(Level.WARNING, "Rollback refused at $id, $undoBlocker", failure)
        }

        private fun undoPosition(chunk: Chunk, diff: TerrainDiff): Boolean {
            val rollback = queueRollback
            if (rollback != null && undoIndex < diff.blocks.size) {
                val change = diff.blocks[undoIndex]
                val block = chunk.getBlock(change.x, change.y, change.z)
                check(!guards.isProtected(target, block.x, block.y, block.z)) { "protected_block" }
                return rollback.undo(change, { block.blockData }) {
                    process(chunk, diff, undoIndex, write = true, undo = true)
                }
            }
            // Failed FAWE sessions can flush a subset. Leave untouched positions alone.
            if (undoIndex < failedBatch || !unchanged(chunk, diff.blocks[undoIndex])) {
                process(chunk, diff, undoIndex, write = true, undo = true)
            }
            return true
        }

        private fun currentReference() = !closed && active === batch && batch.current === this && work?.isDone == false &&
            Bukkit.getWorld(batch.selection.source) === source

        private fun forwardStep(): Boolean {
            // A click can invalidate a pending snapshot before the next player check.
            if (batch.claimsOnly && id in batch.touched) throw LocalProtection("activity")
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
                    if (batch.following.isNotEmpty()) preloads.values.removeIf { it.isDone }
                }
                // Let the shared clock run between hints, especially with a wide claim buffer.
                if (nextHint < batch.following.size && preloads.size < checkNotNull(batch.speed).prefetch) {
                    prefetch(batch.following[nextHint++])
                    return false
                }
                destination = loadedTarget() ?: return false
                if (batch.selection.force) preserved = guards.preserved(checkNotNull(destination), expireContainers)
                checkTarget()
                checkedTick = Bukkit.getCurrentTick()
                loading = null
                if (batch.quickForce) approval = ForceApproval(checkNotNull(destination), expireContainers, checkNotNull(preserved))
            }
            if (comparing == null) {
                val chunk = readyTarget() ?: return false
                if (batch.quickForce) {
                    if (checkedTick != Bukkit.getCurrentTick()) {
                        checkTarget()
                        checkedTick = Bukkit.getCurrentTick()
                    }
                    digest = checkNotNull(approval).step(chunk) ?: return false
                    if (batch.previewOnly) return true
                    check(batch.proof?.approved?.get(id) == digest) { "containers_changed" }
                }
                val a = chunkData("target snapshot") { chunk.getChunkSnapshot(false, true, false) }
                val targetTiles = preserved.orEmpty()
                val bottom = target.minHeight
                val top = target.maxHeight
                val window = clip
                val includeContainers = expireContainers
                val force = batch.selection.force
                val queued = batch.queuedAt != null
                val detailed = batch.owner != null && !batch.quickForce && (batch.proof != null || batch.previewOnly)
                // Capture the reference on its Paper callback, then compare the two immutable
                // snapshots directly on the worker without another main-thread round trip.
                val claimsOnly = batch.claimsOnly
                comparing = readReference(source, id.x, id.z, force, includeContainers, batch.speed?.adaptive == true,
                    claimsOnly, ::currentReference).thenCompose { ref ->
                    worker.submit {
                        val fixed = targetTiles + ref.preserved
                        check(a.x == id.x && a.z == id.z && ref.snapshot.x == id.x && ref.snapshot.z == id.z) {
                            "Wrong chunk snapshot"
                        }
                        val diff = chunkData("comparison") {
                            TerrainDiff.compare(a, ref.snapshot, bottom, top, window, includeContainers,
                                fixed, tileTypes, force, queued, claimsOnly)
                        }
                        diff to if (detailed) diff.digest() else ""
                    }
                }
            }
            if (result == null) {
                val future = checkNotNull(comparing)
                if (!queue.await(future)) return false
                val (diff, fingerprint) = checkNotNull(future.getNow(null))
                digest = fingerprint
                terrain.validate(target, source)
                result = diff
                if (batch.claimsOnly && diff.containers.any { it.after.material in tileTypes }) {
                    referenceTiles = readReferenceTiles(source, id.x, id.z, diff, tileTypes, ::currentReference)
                }
            }
            referenceTiles?.let { if (!queue.await(it)) return false }
            val diff = checkNotNull(result)
            val chunk = readyTarget() ?: return false
            if (checkedTick != Bukkit.getCurrentTick()) {
                checkTarget()
                checkedTick = Bukkit.getCurrentTick()
            }
            if (verified < diff.size) {
                process(chunk, diff, verified++, false)
                return false
            }
            if (written == 0 && !batch.quickForce) {
                if (inventories.isNotEmpty()) {
                    val hash = MessageDigest.getInstance("SHA-256")
                    inventories.values.forEach(hash::update)
                    digest = checkNotNull(digest) + HexFormat.of().formatHex(hash.digest())
                }
                check(batch.proof == null || batch.proof.approved[id] == digest) {
                    if (batch.proof?.recalculateTerrain == true) "containers_changed" else "changed_after_preview"
                }
            }
            if (batch.previewOnly || diff.size == 0) return true
            val history = checkNotNull(history) { HISTORY_UNAVAILABLE }
            check(history.ready) { HISTORY_UNAVAILABLE }
            // A Bukkit plugin ticket promotes a chunk to entity-ticking and can generate neighbours.
            // Only pin the target when the verified changes are actually going to be written.
            if (written == 0) {
                // Pressure can appear during comparison. Finish this attempt without edits.
                // WorldQueue already admitted its single chunk and paces the next poll itself.
                if (batch.queuedAt == null && history.congested) {
                    retryAfterHistory = true
                    return true
                }
                retain(chunk)
                checkTarget()
            }
            // Finish ordinary terrain and biomes first. Never yield between the two
            // halves of a chest or prolong a small inventory write across server ticks.
            val end = if (fawe?.isEnabled == true) batchEnd(diff.blocks, written) else written
            if (end > written) {
                // Recheck the actor, provider and exact current data for every position immediately
                // before this indivisible write. Tile edits always take their own snapshot path.
                for (i in written until end) process(chunk, diff, i, false)
                val start = written
                failedBatch = start
                written = end
                try {
                    history.batch(chunk, diff.blocks, start, end) {
                        FaweTerrain.write(chunk, diff.blocks, start, end)
                    }
                } catch (failure: LinkageError) {
                    throw IllegalStateException("FAWE API mismatch", failure)
                }
                failedBatch = Int.MAX_VALUE
            } else if (written < diff.containerStart) {
                process(chunk, diff, written, true)
                written++
            } else {
                do {
                    process(chunk, diff, written, true)
                    written++
                    check(history.ready) { HISTORY_UNAVAILABLE }
                } while (written < diff.size && written - diff.containerStart !in diff.batchEnds)
            }
            check(history.ready) { HISTORY_UNAVAILABLE }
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
                guards.claimRejection(target, id.x, id.z, settings.claimRadius, settings.requireLands, settings.requireWorldGuard,
                    bufferRegions = batch.claimsOnly)
                    ?.let { error(it) }
                checkInactivity()
            }
            if (batch.owner == null && batch.queuedAt == null) check(target.isChunkLoaded(id.x, id.z)) { "chunk_unavailable" }
            loading = if (batch.speed?.adaptive == true && target.isChunkLoaded(id.x, id.z)) {
                CompletableFuture.completedFuture(target.getChunkAt(id.x, id.z, false))
            } else target.getChunkAtAsync(id.x, id.z, false)
        }

        // Warm only bounded read hints. No snapshots, approval, player-world generation or plugin tickets.
        // Paper can release both chunks immediately. The next job repeats all live checks.
        private fun prefetch(next: ChunkId) {
            if (next in preloads || target.isChunkLoaded(next.x, next.z) && source.isChunkLoaded(next.x, next.z)) return
            if (!insideQueueBorder(target, next.x, next.z) || !insideQueueBorder(source, next.x, next.z)) return
            if (!batch.claimsOnly && !wilderness.unchangedSince(next, checkNotNull(batch.queuedAt))) return
            if (guards.claimRejection(target, next.x, next.z, settings.claimRadius,
                    settings.requireLands, settings.requireWorldGuard, bufferRegions = batch.claimsOnly) != null) return
            preloads[next] = target.getChunkAtAsync(next.x, next.z, false).thenCompose { chunk ->
                if (!Bukkit.isPrimaryThread() || closed || interrupted || active !== batch || batch.cancelled ||
                    batch.current !== this || chunk == null || chunk.world !== target || !chunk.isLoaded ||
                    chunk.x != next.x || chunk.z != next.z || Bukkit.getWorld(next.world) !== target ||
                    Bukkit.getWorld(batch.selection.source) !== source || source.players.isNotEmpty() ||
                    !insideQueueBorder(target, next.x, next.z) || !insideQueueBorder(source, next.x, next.z) ||
                    (!batch.claimsOnly && !wilderness.unchangedSince(next, checkNotNull(batch.queuedAt))) || !providersReady() ||
                    guards.rejection(chunk, settings.playerRadius, settings.claimRadius, settings.requireLands,
                        settings.requireWorldGuard, allowedEntities = batch.allowedEntities,
                        claimsOnly = batch.claimsOnly) != null) CompletableFuture.completedFuture(null)
                else source.getChunkAtAsync(next.x, next.z, true)
            }.thenAccept { }
        }

        // A non-ticking read may expire while Paper creates the reference or the worker compares
        // snapshots. Reopen only an existing manual target and recheck all guards before use.
        private fun readyTarget(): Chunk? {
            val chunk = checkNotNull(destination)
            if (loading == null && chunk.isLoaded) return chunk
            check((batch.owner != null || batch.queuedAt != null) && written == 0) { "chunk_unavailable" }
            if (loading == null) requestTarget()
            val fresh = loadedTarget() ?: return null
            loading = null
            destination = fresh
            checkedTick = null
            return fresh
        }

        private fun loadedTarget(): Chunk? {
            val future = checkNotNull(loading)
            if (!queue.await(future)) return null
            val chunk = checkNotNull(future.getNow(null)) { "not_generated" }
            check(chunk.world === target && chunk.x == id.x && chunk.z == id.z && chunk.isLoaded) { "chunk_unavailable" }
            return chunk
        }

        private fun retain(chunk: Chunk) {
            val acquired = tickets.acquire(chunk)
            check(acquired is PaperChunkTicketAcquireResult.Acquired) { "Не удалось удержать чанк" }
            leases.add(acquired.lease)
        }

        private fun checkBorders() {
            if (batch.queuedAt != null) {
                check(insideQueueBorder(target, id.x, id.z) && insideQueueBorder(source, id.x, id.z)) { "outside_border" }
            }
            for (world in listOf(target, source)) {
                val border = world.worldBorder
                for (offset in listOf(0.5, 15.5)) {
                    check(border.isInside(Location(world, id.x * 16 + offset, 0.0, id.z * 16 + offset))) { "outside_border" }
                }
            }
        }

        private fun checkInactivity() {
            batch.queuedAt?.let {
                check(batch.claimsOnly || wilderness.unchangedSince(id, it)) { "recent_activity" }
                return
            }
            wilderness.hold(id, policy?.inactivity ?: 0, System.currentTimeMillis())?.let { error(it.code) }
        }

        private fun checkTarget() {
            batch.checkAuthority()
            refreshActorBounds()
            checkBorders()
            check(source.players.isEmpty()) { "В эталоне есть игроки" }
            check(providersReady()) { "block_protection_unavailable" }
            guards.rejection(checkNotNull(destination), settings.playerRadius, settings.claimRadius, settings.requireLands,
                settings.requireWorldGuard, expireContainers, batch.ignoredPlayer, allowedClaims, preserved, batch.allowedEntities,
                batch.claimsOnly) { live ->
                // Reading an unrelated pending tile can materialize it between ticks.
                val diff = result ?: return@rejection false
                if ((0 until diff.size).any { diff.protectedAt(it, live) }) return@rejection false
                preserved = live
                true
            }?.let {
                if (it in LocalProtection.reasons) throw LocalProtection(it)
                error(it)
            }
            if (!batch.selection.force) checkInactivity()
        }

        private fun checkBlock(x: Int, y: Int, z: Int, undo: Boolean, reason: String) {
            if (!guards.isProtected(target, x, y, z)) return
            // ArcCore also denies on service errors. Only classify the denial here, never
            // grant a write. An unconfirmed veto cannot advance a queue as a normal skip.
            if (!undo && batch.queuedAt != null) {
                val confirmed = protectionRead(false) {
                    plugin.server.servicesManager.getRegistrations(ArcBlockProtectionService::class.java).any {
                        check(it.plugin.isEnabled)
                        it.provider.isProtected(target.uid, x, y, z)
                    }
                }
                check(confirmed) { "block_protection_unavailable" }
            }
            error(reason)
        }

        private fun process(chunk: Chunk, diff: TerrainDiff, index: Int, write: Boolean, undo: Boolean = false) {
            if (index < diff.blocks.size || index >= diff.containerStart) {
                val tile = index >= diff.containerStart
                val change = (if (tile) diff.containers[index - diff.containerStart] else diff.blocks[index]).direction(undo)
                val block = chunk.getBlock(change.x, change.y, change.z)
                check(actorBounds?.touchesBlock(block.x, block.y, block.z) != true) { "actor_position" }
                if (!block.blockData.sameState(change.before)) {
                    if (!tile && !undo) throw TerrainConflict()
                    error("changed_during_work")
                }
                checkBlock(block.x, block.y, block.z, undo, "protected_block")
                if (!tile) {
                    if (SignEdits.isSign(diff.blocks[index].before.material)) {
                        check(batch.selection.force) { "block_entity" }
                        if (undo) checkNotNull(history).edit(block, change) {
                            SignEdits.restore(block, change.after, checkNotNull(signs[index]))
                        }
                        else {
                            val original = SignEdits.capture(block)
                            val hash = SignEdits.fingerprint(original)
                            checkApproved(change, hash)
                            if (!write) inventories[index] = hash
                            else {
                                check(hash.contentEquals(inventories[index])) { "changed_during_work" }
                                signs[index] = original
                                checkNotNull(history).edit(block, change, original) {
                                    SignEdits.replace(block, change.after, original)
                                }
                            }
                        }
                        return
                    }
                    if (write) checkNotNull(history).edit(block, change) { block.setBlockData(change.after, false) }
                    return
                }
                check(expireContainers || batch.claimsOnly) { "container_unavailable" }
                ContainerEdits.check(block, change.after) { x, y, z ->
                    x shr 4 == id.x && z shr 4 == id.z &&
                        (x and 15) in clip.x1..clip.x2 && (z and 15) in clip.z1..clip.z2 &&
                        !guards.isProtected(target, x, y, z)
                }?.let { error(it) }
                if (batch.claimsOnly) {
                    if (!write) return
                    try {
                        if (undo) checkNotNull(tileEdits[index]).undo(block, checkNotNull(history))
                        else {
                            val state = referenceTiles?.getNow(null)?.get(index)
                            check((state != null) == (change.after.material in tileTypes)) { "reference_block_entity" }
                            val edit = chunkData("tile snapshot") { ClaimsTile.capture(block, change, state) }
                            tileEdits[index] = edit
                            edit.apply(block, checkNotNull(history))
                        }
                    } catch (failure: LinkageError) {
                        throw IllegalStateException("Ошибка API блоков с данными", failure)
                    }
                    return
                }
                if (!write) {
                    ContainerEdits.capture(block)?.let {
                        val hash = ContainerEdits.fingerprint(it)
                        checkApproved(change, hash)
                        inventories[index] = hash
                        containers++
                    }
                } else if (undo) {
                    checkNotNull(history).edit(block, change) { ContainerEdits.restore(block, change.after, originals[index]) }
                } else {
                    val original = ContainerEdits.capture(block)
                    if (original != null) {
                        check(ContainerEdits.fingerprint(original).contentEquals(inventories[index])) { "changed_during_work" }
                        originals[index] = original
                    }
                    checkNotNull(history).edit(block, change, original) {
                        ContainerEdits.replace(block, change.after, original)
                    }
                }
            } else {
                val change = diff.biomes[index - diff.blocks.size].direction(undo)
                val block = chunk.getBlock(change.x, change.y, change.z)
                check(block.biome.key == change.before.key) { "changed_during_work" }
                for (x in block.x..block.x + 3) for (y in block.y..block.y + 3) for (z in block.z..block.z + 3) {
                    checkBlock(x, y, z, undo, "protected_biome")
                }
                if (write) {
                    block.biome = change.after
                    if (undo) check(block.biome.key == change.after.key) { "rollback_write_failed" }
                }
            }
        }

        private fun unchanged(chunk: Chunk, c: Change<BlockData>) = chunk.getBlock(c.x, c.y, c.z).blockData.sameState(c.before)

        private fun checkApproved(change: Change<BlockData>, hash: ByteArray) {
            val key = tileKey(change.x, change.y, change.z)
            check(approval?.matches(key, change.before, hash) != false) { "containers_changed" }
        }
    }

    private companion object {
        fun reasonLabel(code: String) = when (code) {
            "lands_claim", "worldguard_region" -> "Приват или его буфер"
            "history_warmup" -> "Ещё действует защита по времени"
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
            "containers_changed" -> "Изменились контейнеры или таблички"
            "sign_unavailable", "sign_protected" -> "Защищённая табличка"
            "reference_unavailable" -> "Не загрузился эталон"
            "chunk_unavailable" -> "Не загрузился чанк мира"
            "container_unavailable" -> "Недоступный контейнер"
            "outside_border" -> "За границей мира"
            else -> "Чанк недоступен"
        }

        val SKIPS = setOf(
            "lands_claim", "worldguard_region", "block_entity", "reference_block_entity",
            "protected_entity", "protected_block", "protected_biome", "player_nearby", "actor_position",
            "activity", "claims_changed", "recent_activity", "history_warmup", "container_boundary", "container_viewed",
            "container_unavailable", "containers_changed", "sign_unavailable", "sign_protected",
            "changed_after_preview", "changed_during_work", "outside_border",
            "not_generated", "chunk_unavailable", "reference_unavailable",
        )
    }
}

// Small edits cost less through Bukkit. The queue checks its clock between bounded batches.
internal fun batchEnd(changes: List<Change<BlockData>>, start: Int): Int {
    if (changes.size - start < 32) return start
    var end = start
    while (end < changes.size && end - start < 512) {
        val c = changes[end]
        if (c.before.material !in batchTypes || c.after.material !in batchTypes) break
        end++
    }
    return if (end - start >= 32) end else start
}

// Section writes bypass vanilla's point-of-interest bookkeeping. Only batch known terrain
// and plain building blocks. Workstations, portals, fluids and tile states stay on Bukkit.
private val batchTypes = java.util.EnumSet.of(
    Material.AIR, Material.CAVE_AIR, Material.VOID_AIR, Material.STONE, Material.GRANITE, Material.DIORITE,
    Material.ANDESITE, Material.COBBLESTONE, Material.MOSSY_COBBLESTONE, Material.STONE_BRICKS,
    Material.DEEPSLATE, Material.COBBLED_DEEPSLATE, Material.TUFF, Material.CALCITE, Material.BEDROCK,
    Material.GRASS_BLOCK, Material.DIRT, Material.COARSE_DIRT, Material.ROOTED_DIRT, Material.PODZOL,
    Material.SAND, Material.RED_SAND, Material.SANDSTONE, Material.RED_SANDSTONE, Material.GRAVEL,
    Material.CLAY, Material.MUD, Material.MOSS_BLOCK, Material.SNOW_BLOCK, Material.ICE, Material.PACKED_ICE,
    Material.NETHERRACK, Material.END_STONE, Material.TERRACOTTA, Material.GLASS, Material.BRICKS,
).apply {
    Material.entries.filterTo(this) { material ->
        val name = material.name
        !name.startsWith("LEGACY_") && (name.endsWith("_ORE") || name.endsWith("_CONCRETE") ||
            name.endsWith("_PLANKS") || name.endsWith("_WOOL") || name.endsWith("_LOG") ||
            name.endsWith("_TERRACOTTA") || name.endsWith("_STAINED_GLASS"))
    }
}
