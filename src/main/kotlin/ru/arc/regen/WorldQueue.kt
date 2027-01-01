package ru.arc.regen

import org.bukkit.Bukkit
import org.bukkit.World
import org.bukkit.configuration.file.YamlConfiguration
import org.bukkit.entity.EntityType
import org.bukkit.plugin.java.JavaPlugin
import ru.arc.core.BoundedAsyncExecutor
import ru.arc.core.LifecycleTaskScope
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.concurrent.CompletableFuture
import java.util.logging.Level

/** Only a console-confirmed pass over the same managed world may continue on restart. */
internal class WorldQueue(
    private val plugin: JavaPlugin,
    private val tasks: LifecycleTaskScope,
    private val settings: RegenSettings,
    private val activity: ActivityLedger,
    private val engine: RegenEngine,
) {
    private val io = BoundedAsyncExecutor("arcregen-queue", capacity = 2)
    private val root = plugin.dataPath
    private val store by lazy { queueStore(root) }
    private val token = tasks.token()
    private var plan: QueuePlan? = null
    private var recoveryHead: Int? = null
    private var filter: QueueFilter? = null
    private var filling = false
    private val running get() = plan?.running == true
    private val claimsOnly get() = plan?.mode == QueueMode.CLAIMS_ONLY
    // Entity exceptions still expire on pause or restart.
    private var allowedEntities = emptySet<EntityType>()
    private var waitingForPlayer = false
    private var waitingForApproval = false
    private var write: CompletableFuture<QueuePlan>? = null
    private val writing get() = write != null
    private var dirty = false
    private var closed = false
    private data class QueueFault(val stage: String, val detail: String)
    private var fault: QueueFault? = null
    private var speed = settings.queueSpeed()
    private var pace = QueuePace(speed.interval, speed.adaptive)
    private var untilPoll = pace.pollTicks
    private var reloading = false
    val pollTicks get() = pace.pollTicks

    fun load(): CompletableFuture<QueuePlan?> = io.submit { store.loadOrNull() }

    fun reloadSpeed(configured: RegenSettings, reply: (String) -> Unit) {
        check(!closed && !reloading) { "Дождитесь загрузки настроек" }
        reloading = true
        io.submit {
            val yaml = YamlConfiguration()
            try {
                yaml.load(root.resolve("config.yml").toFile())
            } catch (_: Exception) {
                error("Не удалось прочитать config.yml. Проверьте файл и синтаксис YAML")
            }
            configured.reloadedSpeed(yaml)
        }.whenComplete { next, failure ->
            tasks.runSync(token) {
                if (closed) return@runSync
                reloading = false
                if (failure != null) {
                    reply("Скорость не изменена. ${(failure.cause ?: failure).message}")
                    return@runSync
                }
                if (next.interval != speed.interval || next.adaptive != speed.adaptive) {
                    pace = QueuePace(next.interval, next.adaptive)
                    untilPoll = pace.pollTicks
                }
                speed = next
                reply("Скорость очереди со следующего чанка · ${speed.description()}")
            }
        }
    }

    fun attach(saved: QueuePlan?, previous: ActivityLedger.Snapshot) {
        plan = saved ?: return
        // Even a paused file can be from a shutdown mid-edit, before the first result or with prior deferrals.
        recoveryHead = saved.next()
        if (saved.running) {
            try {
                // An older history gap is allowed, but a failed pause can leave a stale running file.
                if (claimsOnly) check(previous.clean && saved.target in previous.coverage) {
                    "Нет подтверждения штатной остановки. Проверьте очередь перед продолжением с $CLAIMS_ONLY"
                }
                resumeTarget(saved, claimsOnly)
            } catch (error: Exception) {
                failed("resume", error)
                checkpoint()
            }
        } else if (settings.managedVanilla && saved.remaining > 0) {
            val rule = settings.rules.single()
            if (!saved.matches(findWorld(rule.target)?.uid, findWorld(rule.reference)?.uid, guardKey())) {
                fault = QueueFault("binding", "Изменились мир, эталон, версия или защиты. Нужна новая проверка через queue rebuild")
            }
        }
        plugin.logger.info(status())
    }

    /** A paused pass also suppresses the old automatic worker for this single-world binding. */
    val holdsAutomatic get() = settings.managedVanilla &&
        (filling || writing || dirty || fault != null || (plan?.remaining ?: 0) > 0)

    private fun waitingForConfirmation(p: QueuePlan) =
        engine.manualPending && p.next()?.let { engine.awaitingConfirmation(p.chunk(it)) } == true

    fun playerStatus(): String? {
        if (filling) return "Фоновая очередь · поиск чанков · проверено ${filter?.inspected ?: 0}"
        val p = plan?.takeIf { it.remaining > 0 } ?: return null
        val phase = when {
            fault != null -> "остановлена из-за ошибки"
            !running && (writing || engine.queueBusy) -> "останавливается"
            !running -> "на паузе"
            engine.manualBusy -> "уступает ручному заданию"
            waitingForPlayer -> "ждёт выхода игрока из чанка"
            waitingForConfirmation(p) -> "ждёт подтверждения участка"
            engine.writeBlocker != null -> "ждёт CoreProtect"
            pace.multiplier == 0 -> "ждёт снижения нагрузки"
            else -> null
        }
        val deferred = p.deferred.cardinality()
        val progress = when {
            !running -> "осталось чанков — ${p.remaining}"
            p.remaining == deferred -> {
                val end = p.deferred.length()
                val left = if (p.retryFrom >= end) 0 else p.deferred.get(p.retryFrom, end).cardinality()
                "повторная проверка · осталось проверить $left · отложено ${deferred - left}"
            }
            else -> "проверено ${p.total - p.remaining + deferred} из ${p.total} · отложено $deferred"
        }
        return "Фоновая очередь" + (phase?.let { " · $it" } ?: "") + " · $progress"
    }

    fun summary(): String? {
        if (!settings.managedVanilla) return null
        if (fault != null) return "Очередь остановлена из-за ошибки"
        if (filling) return "Идёт поиск чанков"
        val p = plan?.takeIf { it.remaining > 0 } ?: return null
        return if (running) "В очереди чанков — ${p.remaining} из ${p.total}"
            else "Очередь на паузе · осталось ${p.remaining} чанков"
    }

    // Never call status() here. It prunes confirmations, traverses queue masks and includes the resume ID.
    fun debug(): String {
        val p = plan
        val stage = when {
            !settings.managedVanilla -> "disabled"
            fault != null -> "failed"
            filling -> "scanning"
            writing -> "saving"
            p == null -> "empty"
            p.remaining == 0 -> "complete"
            !running -> if (engine.queueBusy) "stopping" else "paused"
            engine.manualBusy -> "manual"
            waitingForPlayer -> "player"
            waitingForApproval -> "confirmation"
            engine.writeBlocker != null -> "history"
            pace.multiplier == 0 -> "load"
            else -> "running"
        }
        val progress = when {
            filling -> "inspected=${filter?.inspected ?: 0}"
            p == null -> "plan=none"
            else -> "remaining=${p.remaining}/${p.total} changed=${p.changed} unchanged=${p.unchanged} skipped=${p.skipped}"
        }
        return "queue=$stage $progress failureStage=${fault?.stage ?: "none"} dirty=$dirty claimsOnly=$claimsOnly intervalTicks=${speed.interval} " +
            "adaptive=${speed.adaptive} multiplier=${pace.multiplier} nextPollTicks=${if (running) untilPoll else "none"}"
    }

    fun status(): String {
        if (filling) return "Очередь · заполнение, проверено=${filter?.inspected ?: 0}, запись выключена"
        val p = plan ?: return "Очередь пуста" + (fault?.let { " · ${it.detail}" } ?: "")
        val phase = when {
            fault != null -> "ошибка · пауза (${fault?.detail})"
            p.remaining == 0 -> "завершена"
            running && engine.manualBusy -> "уступает ручному заданию"
            running && waitingForPlayer -> "ожидание выхода игрока из чанка"
            running && waitingForConfirmation(p) -> "ожидание подтверждения участка"
            writing && running -> "сохранение"
            running && engine.writeBlocker != null -> "ожидание CoreProtect"
            running -> "в работе"
            writing || engine.queueBusy -> "остановка"
            else -> "пауза"
        }
        val first = p.deferred.nextSetBit(0).takeIf { it >= 0 }?.let(p::chunk)
        val pending = if (first == null) "" else " (первый ${first.x} ${first.z})"
        val tempo = when {
            !running || !speed.adaptive -> ""
            pace.multiplier == 0 -> "темп=ожидание снижения нагрузки, "
            else -> "темп=×${pace.multiplier}, "
        }
        val exceptions = when {
            claimsOnly -> "$CLAIMS_ONLY, буфер приватов=${settings.claimRadius}, "
            allowedEntities.isEmpty() -> ""
            else -> "исключения=" + queueEntityFlags.filterValues { it in allowedEntities }.keys.joinToString(" ") + ", "
        }
        return "Очередь $phase · id=${p.id}, всего=${p.total}, осталось=${p.remaining}, " +
            "восстановлено=${p.changed}, совпало=${p.unchanged}, пропущено=${p.skipped}, " +
            "отложено=${p.deferred.cardinality()}$pending, $tempo${speed.description()}, " +
            "Lands=${p.lands}, WorldGuard=${p.worldGuard}, граница=${p.outside}, " +
            "${exceptions}таймер=обход для очереди, сохранено=${!dirty && !writing && !engine.queueBusy}"
    }

    private fun worlds(): Pair<World, World> {
        check(settings.managedVanilla) { "Для очереди нужна управляемая пара Vanilla" }
        val rule = settings.rules.single()
        val target = checkNotNull(findWorld(rule.target)) { "Мир не загружен" }
        val reference = checkNotNull(findWorld(rule.reference)) { "Эталон не загружен" }
        engine.validateQueue(target, reference)
        return target to reference
    }

    // A provider that existed at fill must not silently become optional across a restart.
    private fun guardKey(): Long {
        val manager = plugin.server.pluginManager
        return queueGuardKey(settings, manager.isPluginEnabled("Lands"), manager.isPluginEnabled("WorldGuard"),
            plugin.server.minecraftVersion, engine.blockProviders.names())
    }

    private fun resumeTarget(p: QueuePlan, onlyClaims: Boolean): World {
        val (target, reference) = worlds()
        check(p.matches(target.uid, reference.uid, guardKey())) {
            "Изменились мир, эталон, версия или защиты. Перепроверьте очередь через queue rebuild"
        }
        check(p.created <= System.currentTimeMillis() && (onlyClaims || activity.covers(p.target, p.created))) {
            "История действий после сканирования неполная"
        }
        if (onlyClaims) engine.requireClaimsOnlySupport()
        return target
    }

    private fun stop() {
        val current = plan ?: return
        if (current.running) {
            pace.reset()
            allowedEntities = emptySet()
            waitingForPlayer = false
            waitingForApproval = false
            plan = current.copy(mode = QueueMode.PAUSED)
            dirty = true
        }
    }

    fun command(args: List<String>, allowed: Set<EntityType> = emptySet(), onlyClaims: Boolean = false, reply: (String) -> Unit) {
        val action = args.getOrNull(1)?.lowercase()
        when {
            action == "status" && args.size == 2 -> reply(status())
            action == "pause" && args.size == 2 -> {
                stop()
                engine.pauseQueue()
                checkpoint()
                reply(status())
            }
            action == "fill" && args.size == 3 || action == "rebuild" && args.size == 4 -> {
                val (target, reference) = worlds()
                require(target.matchesWorld(args[2])) { "Неверный мир" }
                check(!filling && !running && !writing && !dirty && !engine.busy) { "Выполняется другое задание" }
                if (action == "rebuild") {
                    require(args[3] == plan?.id) { "Не совпадает номер очереди" }
                } else check((plan?.remaining ?: 0) == 0) { "Уже есть очередь. /arcregen queue status" }
                fill(target, reference, reply)
            }
            action == "resume" && args.size in 3..4 -> {
                val p = checkNotNull(plan) { "Очередь пуста" }
                check(!running && !filling && !writing && !engine.busy && p.remaining > 0) { "Проверьте /arcregen queue status" }
                val target = resumeTarget(p, onlyClaims)
                require(target.matchesWorld(args[2])) { "Неверный мир" }
                if (args.size == 3) {
                    return reply("Без ожидания срока могут исчезнуть постройки вне приватов. " +
                        "Для запуска ${p.remaining} чанков подтвердите: /arcregen queue resume ${target.name} ${p.id}")
                }
                require(args[3] == p.id) { "Не совпадает номер очереди" }
                check(!dirty) { "Не сохранён прогресс. Повторите /arcregen queue pause" }
                if (onlyClaims) {
                    require(allowed.isEmpty()) { "$CLAIMS_ONLY используется отдельно" }
                    plugin.logger.info("$CLAIMS_ONLY · ${target.name} · ${p.id} · осталось=${p.remaining}, " +
                        "буфер приватов=${settings.claimRadius}, постройки и вещи вне приватов могут исчезнуть")
                }
                plan = p.resumed().copy(mode = if (onlyClaims) QueueMode.CLAIMS_ONLY else QueueMode.NORMAL)
                allowedEntities = allowed
                fault = null
                dirty = true
                checkpoint(reply)
                reply(status())
            }
            else -> reply("/arcregen queue fill <мир> · status · pause · resume <мир>")
        }
    }

    private fun fill(target: World, source: World, reply: (String) -> Unit) {
        val path = target.worldPath.resolve("region")
        val start = System.currentTimeMillis()
        val targetId = target.uid
        val sourceId = source.uid
        val guards = guardKey()
        check(activity.covers(targetId, start)) { "Нет наблюдения за действиями в мире" }
        filling = true
        fault = null
        reply(status())
        io.submit { scanSavedRegions(path) }.thenCompose { regions ->
            tasks.callSync(token) {
                check(!closed && regions.isNotEmpty()) { "Нет сохранённых регионов" }
                engine.validateQueue(target, source)
                val scan = engine.filterQueue(target, source, regions)
                filter = scan
                engine.inspect(scan).thenApply {
                    check(!closed)
                    engine.validateQueue(target, source)
                    check(guards == guardKey()) { "Защиты сменились во время сканирования" }
                    scan.finish(targetId, sourceId, start).copy(guardKey = guards)
                }
            }.thenCompose { it }
        }.thenCompose { verified ->
            io.submit { store.write(verified) }
        }.whenComplete { saved, error ->
            tasks.runSync(token) {
                if (closed) return@runSync
                filling = false
                filter = null
                if (error == null) {
                    plan = saved
                    recoveryHead = null
                } else failed("scan", error)
                reply(status())
            }
        }
    }

    private fun failed(stage: String, error: Throwable) {
        stop()
        fault = QueueFault(stage, (error.cause ?: error).message ?: "сбой")
        plugin.logger.log(Level.WARNING, "Очередь приостановлена", error)
    }

    // Keep a single timer through reloads. A fixed interval still samples load only when due.
    fun poll() {
        if (closed || !running || --untilPoll > 0) return
        untilPoll = pace.pollTicks
        tick()
    }

    fun tick() {
        if (closed || !running) return
        try {
            if (speed.adaptive && engine.queueBusy) engine.pumpQueue()
            // The pump can finish or pause a job synchronously and replace the saved plan.
            val p = plan?.takeIf { it.running } ?: return
            val idle = !writing && !engine.busy
            waitingForApproval = idle && waitingForConfirmation(p)
            val available = idle && !waitingForApproval && engine.writeBlocker == null
            if (!pace.allow(plugin.server.averageTickTime, plugin.server.tps[0], available)) return
            check(p.guardKey == guardKey()) { "Изменились защиты очереди" }
            check(claimsOnly || activity.covers(p.target, p.created)) { "История действий после сканирования неполная" }
            val index = checkNotNull(p.next())
            if (claimsOnly && index < p.cursor) {
                val id = p.chunk(index)
                waitingForPlayer = checkNotNull(Bukkit.getWorld(p.target)).players.any {
                    val at = it.location
                    at.blockX shr 4 == id.x && at.blockZ shr 4 == id.z
                }
                if (waitingForPlayer) return
            }
            val admitted = if (pace.multiplier >= 20 || speed.prefetch == 0) speed else speed.copy(prefetch = 0)
            engine.queued(p, index, admitted, allowedEntities, claimsOnly) { outcome ->
                if (closed) return@queued
                // Visit an occupied chunk again after the main pass. Only the retry waits in place.
                val result = when {
                    claimsOnly && index >= p.cursor && outcome == QueueResult.WAIT_FOR_PLAYER -> QueueResult.DEFERRED
                    index == recoveryHead && outcome == QueueResult.SKIPPED -> QueueResult.DEFERRED
                    else -> outcome
                }
                // A pause during the job supersedes the captured permission, even on a late success.
                val current = checkNotNull(plan)
                val next = current.advance(index, result)
                waitingForPlayer = running && result == QueueResult.WAIT_FOR_PLAYER
                recoveryHead = if (result == QueueResult.HALT) index else null
                plan = next
                if (result == QueueResult.HALT || next.next() == null) stop()
                if (next !== current) dirty = true
                // Commit the new cursor and the deferred entry atomically before issuing more work.
                if (!running || result == QueueResult.DEFERRED || index < p.cursor ||
                    (next.total - next.remaining) % 32 == 0) checkpoint()
            }
        } catch (error: Exception) {
            failed("dispatch", error)
            checkpoint()
        }
    }

    private fun checkpoint(onStarted: ((String) -> Unit)? = null) {
        if (!dirty || writing) return
        val current = checkNotNull(plan)
        val saving = io.submit { store.write(current) }
        write = saving
        saving.whenComplete { _, failure ->
            tasks.runSync(token) {
                if (closed) return@runSync
                write = null
                if (failure != null) {
                    failed("checkpoint", failure)
                    // One attempt to revoke a previous running snapshot. Never loop on a disk fault.
                    if (current.running) checkpoint()
                } else {
                    dirty = plan !== current
                    if (dirty) checkpoint()
                    else if (!running) plugin.logger.info(status())
                    else onStarted?.invoke(status())
                }
            }
        }
    }

    fun closeAsync(): CompletableFuture<Unit> {
        if (closed) return io.closeAsync()
        closed = true
        if (running && engine.queueStopPending) {
            stop()
            plugin.logger.warning("Остановка сервера во время отмены или отката. Очередь на паузе, проверьте текущий чанк")
        }
        val pending = plan?.takeIf { dirty }
        val saving = write
        return if (pending == null) io.closeAsync() else io.closeAsync {
            // The serial worker has drained. Its callback may never reach the stopped game thread.
            store.write(if (saving?.isCompletedExceptionally == true) pending.copy(mode = QueueMode.PAUSED) else pending)
        }
    }
}

internal fun queueGuardKey(
    settings: RegenSettings, lands: Boolean, worldGuard: Boolean, minecraftVersion: String,
    blockProviders: Set<String> = settings.blockProviders,
): Long {
    val features = listOf(lands, worldGuard, settings.requireLands, settings.requireWorldGuard,
        settings.claimRadius, settings.playerRadius, blockProviders.sorted())
    // Keep existing ARQ1/ARQ2 passes resumable only on the version that created them.
    val binding = if (minecraftVersion == "1.21.11") features.toString() else "$minecraftVersion $features"
    return ByteBuffer.wrap(MessageDigest.getInstance("SHA-256").digest(binding.encodeToByteArray())).long
}
