package ru.arc.regen

import org.bukkit.World
import org.bukkit.plugin.java.JavaPlugin
import ru.arc.core.BoundedAsyncExecutor
import ru.arc.core.LifecycleTaskScope
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.concurrent.CompletableFuture
import java.util.logging.Level

/** One console-owned pass over a managed vanilla world. Only resume can start edits. */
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
    private var running = false
    private var writing = false
    private var dirty = false
    private var closed = false
    private var fault: String? = null

    fun load(): CompletableFuture<QueuePlan?> = io.submit { store.loadOrNull() }

    fun attach(saved: QueuePlan?) {
        plan = saved ?: return
        recoveryHead = saved.recoveryHead()
        if (settings.managedVanilla && saved.remaining > 0) {
            val rule = settings.rules.single()
            if (!saved.matches(findWorld(rule.target)?.uid, findWorld(rule.reference)?.uid, guardKey())) {
                fault = "Изменились мир, эталон, версия или защиты. Нужна новая проверка через queue rebuild"
            }
        }
        plugin.logger.info(status())
    }

    /** A paused pass also suppresses the old automatic worker for this single-world binding. */
    val holdsAutomatic get() = settings.managedVanilla &&
        (filling || writing || dirty || fault != null || (plan?.remaining ?: 0) > 0)

    fun status(): String {
        if (filling) return "Очередь · заполнение, проверено=${filter?.inspected ?: 0}, запись выключена"
        val p = plan ?: return "Очередь пуста" + (fault?.let { " · $it" } ?: "")
        val phase = when {
            fault != null -> "ошибка · пауза ($fault)"
            p.remaining == 0 -> "завершена"
            running -> "в работе"
            engine.queueBusy -> "остановка"
            else -> "пауза"
        }
        val first = p.deferred.nextSetBit(0).takeIf { it >= 0 }?.let(p::chunk)
        val pending = if (first == null) "" else " (первый ${first.x} ${first.z})"
        return "Очередь $phase · id=${p.id}, всего=${p.total}, осталось=${p.remaining}, " +
            "восстановлено=${p.changed}, совпало=${p.unchanged}, пропущено=${p.skipped}, " +
            "отложено=${p.deferred.cardinality()}$pending, " +
            "Lands=${p.lands}, WorldGuard=${p.worldGuard}, граница=${p.outside}, " +
            "таймер=обход для очереди, сохранено=${!dirty && !writing && !engine.queueBusy}"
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
            plugin.server.minecraftVersion)
    }

    fun command(args: List<String>, reply: (String) -> Unit) {
        val action = args.getOrNull(1)?.lowercase()
        when {
            action == "status" && args.size == 2 -> reply(status())
            action == "pause" && args.size == 2 -> {
                running = false
                engine.pauseQueue()
                if (!writing && dirty) checkpoint()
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
                val (target, reference) = worlds()
                require(target.matchesWorld(args[2])) { "Неверный мир" }
                check(p.matches(target.uid, reference.uid, guardKey())) {
                    "Изменились мир, эталон, версия или защиты. Перепроверьте очередь через queue rebuild"
                }
                check(activity.covers(p.target, p.created)) { "История действий после сканирования неполная" }
                if (args.size == 3) {
                    return reply("Без ожидания срока могут исчезнуть постройки вне приватов. " +
                        "Для запуска ${p.remaining} чанков подтвердите: /arcregen queue resume ${target.name} ${p.id}")
                }
                require(args[3] == p.id) { "Не совпадает номер очереди" }
                check(!dirty) { "Не сохранён прогресс. Повторите /arcregen queue pause" }
                plan = p.resumed()
                fault = null
                running = true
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
                } else failed(error)
                reply(status())
            }
        }
    }

    private fun failed(error: Throwable) {
        running = false
        fault = (error.cause ?: error).message ?: "сбой"
        plugin.logger.log(Level.WARNING, "Очередь приостановлена", error)
    }

    fun tick() {
        if (closed || !running || writing || engine.busy || engine.manualPending) return
        val p = plan ?: return
        try {
            if (plugin.server.averageTickTime > 40.0 || plugin.server.tps[0] < 19.0) return
            check(p.guardKey == guardKey()) { "Изменились защиты очереди" }
            check(activity.covers(p.target, p.created)) { "История действий после сканирования неполная" }
            val index = checkNotNull(p.next())
            engine.queued(p, index) { outcome ->
                if (closed) return@queued
                val result = if (index == recoveryHead && outcome == QueueResult.SKIPPED) QueueResult.DEFERRED else outcome
                val next = p.advance(index, result)
                if (result != QueueResult.HALT) recoveryHead = null
                plan = next
                if (result == QueueResult.HALT || next.next() == null) running = false
                if (next !== p) dirty = true
                // Commit the new cursor and the deferred entry atomically before issuing more work.
                if (!running || result == QueueResult.DEFERRED || index < p.cursor ||
                    (next.total - next.remaining) % 32 == 0) checkpoint()
            }
        } catch (error: Exception) {
            failed(error)
        }
    }

    private fun checkpoint() {
        if (!dirty || writing) return
        val current = checkNotNull(plan)
        writing = true
        io.submit { store.write(current) }.whenComplete { _, failure ->
            tasks.runSync(token) {
                if (closed) return@runSync
                writing = false
                if (failure != null) failed(failure) else {
                    dirty = plan !== current
                    if (!running) plugin.logger.info(status())
                }
            }
        }
    }

    fun closeAsync(): CompletableFuture<Unit> {
        closed = true
        running = false
        val pending = plan?.takeIf { dirty }
        return if (pending == null) io.closeAsync() else io.closeAsync { store.write(pending) }
    }
}

internal fun queueGuardKey(settings: RegenSettings, lands: Boolean, worldGuard: Boolean, minecraftVersion: String): Long {
    val features = listOf(lands, worldGuard, settings.requireLands, settings.requireWorldGuard,
        settings.claimRadius, settings.playerRadius, settings.blockProviders.sorted())
    // Keep existing ARQ1/ARQ2 passes resumable only on the version that created them.
    val binding = if (minecraftVersion == "1.21.11") features.toString() else "$minecraftVersion $features"
    return ByteBuffer.wrap(MessageDigest.getInstance("SHA-256").digest(binding.encodeToByteArray())).long
}
