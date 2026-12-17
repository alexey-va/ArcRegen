package ru.arc.regen

import org.bukkit.Bukkit
import org.bukkit.World
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.player.PlayerQuitEvent
import org.bukkit.event.world.WorldLoadEvent
import org.bukkit.plugin.java.JavaPlugin
import ru.arc.core.LifecycleTaskScope
import java.util.concurrent.CompletableFuture

internal fun World.matchesWorld(value: String) = name == value || key.toString() == value
internal fun findWorld(value: String) = Bukkit.getWorlds().singleOrNull { it.matchesWorld(value) }
internal fun due(last: Long?, delay: Long, now: Long) = delay > 0 && last != null && now - last >= delay

/** Keep automatic activity tracking separate from an explicitly requested world pass. */
internal class RegenActivity(
    private val plugin: JavaPlugin,
    private val tasks: LifecycleTaskScope,
    private val configured: RegenSettings,
) : Listener {
    private val references = VanillaReferences(plugin.server, configured.managedVanilla)
    val settings = references.select(configured)
    private val terrain = TerrainSources(plugin, settings.legacyIris)
    private val wilderness = ActivityLedger(plugin.dataPath.resolve("wilderness"))
    private val unclaimed = ActivityLedger(plugin.dataPath.resolve("unclaimed"))
    val engine = RegenEngine(plugin, tasks, settings, terrain, references, wilderness, ::forget)
    val worldQueue = WorldQueue(plugin, tasks, settings, wilderness, engine)
    private val early = mutableSetOf<ChunkId>()
    private var nextRelease = false
    private var cancelHint: ((ChunkId) -> Unit)? = null
    private var landsListening = false
    @Volatile var ready = false
        private set
    val tracked get() = wilderness.size + unclaimed.size

    fun start(onReady: () -> Unit, onFailure: (Throwable) -> Unit) {
        val guarded = if (configured === settings) settings else {
            plugin.logger.info("Новый эталон ${settings.rules.single().reference}. Прежний эталон сохранён.")
            settings.copy(rules = configured.rules + settings.rules)
        }
        plugin.server.pluginManager.registerEvents(ReferenceAccess(plugin, guarded), plugin)
        plugin.server.pluginManager.registerEvents(this, plugin)
        plugin.server.pluginManager.registerEvents(PlayerBlockActivity(::activity), plugin)
        val token = tasks.token()
        val activity = wilderness.load().thenCombine(unclaimed.load()) { a, b -> a to b }
        val startup = activity.thenCombine(references.read(settings.rules)) { ab, refs -> Triple(ab.first, ab.second, refs) }
        startup.thenCombine(worldQueue.load()) { saved, queue -> saved to queue }.whenComplete { loaded, error ->
            tasks.runSync(token) {
                if (error != null) return@runSync onFailure(error)
                try {
                    val (saved, queue) = loaded
                    references.reopen(saved.third, settings, terrain)
                    wilderness.start(saved.first)
                    unclaimed.start(saved.second)
                    if (settings.rules.any { it.unclaim > 0 } && plugin.server.pluginManager.isPluginEnabled("Lands")) {
                        landsListening = protectionRead(false) {
                            val release = LandsUnclaimListener(tasks) { worldId, x, z ->
                                val world = Bukkit.getWorld(worldId)
                                if (world != null && (settings.rule(world)?.unclaim ?: 0) > 0) {
                                    val id = ChunkId(worldId, x, z)
                                    engine.changed(id)
                                    unclaimed.touch(id, System.currentTimeMillis())
                                }
                            }
                            plugin.server.pluginManager.registerEvents(release, plugin)
                            cancelHint = release::cancelHint
                            true
                        }
                    }
                    if (settings.rules.any { it.unclaim > 0 } && !landsListening) {
                        plugin.logger.warning("Lands unavailable. Unclaim timer disabled.")
                    }
                    if (settings.rules.any { it.inactivity > 0 || it.unclaim > 0 }) {
                        tasks.runTimer(100L, 100L) {
                            CompletableFuture.allOf(wilderness.save(), unclaimed.save()).whenComplete { _, failure ->
                                if (failure != null) tasks.runSync(token) { onFailure(failure) }
                            }
                        }
                        tasks.runTimer(settings.interval, settings.interval, ::scan)
                        if (settings.managedVanilla) {
                            val poll = worldQueue.pollTicks
                            tasks.runTimer(poll, poll) { if (ready) worldQueue.tick() }
                        }
                    }
                    fun markReady() {
                        val now = System.currentTimeMillis()
                        val monitored = Bukkit.getWorlds().filter { (settings.rule(it)?.inactivity ?: 0) > 0 }
                        wilderness.watch(monitored.mapTo(mutableSetOf()) { it.uid }, now)
                        for (id in early) {
                            unclaimed.forget(id)
                            if (monitored.any { it.uid == id.world }) wilderness.touch(id, now)
                        }
                        early.clear()
                        worldQueue.attach(queue)
                        ready = true
                        onReady()
                    }
                    if (settings.managedVanilla) {
                        val rule = settings.rules.single()
                        val target = checkNotNull(findWorld(rule.target)) { "Мир ${rule.target} не загружен" }
                        check(terrain.kind(target) == "vanilla")
                        if (saved.third.isEmpty()) {
                            check(findWorld(rule.reference) == null) { "Эталон существует без привязки ArcRegen" }
                            plugin.logger.info(terrain.prepare(target, rule.reference))
                            val reference = checkNotNull(findWorld(rule.reference))
                            references.remember(target, reference).whenComplete { _, failure ->
                                tasks.runSync(token) { if (failure != null) onFailure(failure) else markReady() }
                            }
                            return@runSync
                        }
                        references.validate(target, checkNotNull(findWorld(rule.reference)) { "Эталон не загружен" })
                    }
                    markReady()
                } catch (failure: Throwable) {
                    onFailure(failure)
                }
            }
        }
    }

    fun prepare(target: World, name: String, reply: (String) -> Unit) {
        val message = terrain.prepare(target, name)
        if (terrain.kind(target) != "vanilla") return reply(message)
        val world = checkNotNull(findWorld("minecraft:$name"))
        val token = tasks.token()
        references.remember(target, world).whenComplete { _, failure ->
            tasks.runSync(token) {
                if (failure == null) reply(message)
                else {
                    plugin.logger.warning("Cannot record vanilla reference $name — $failure")
                    reply("Эталон создан, но не удалось сохранить привязку для запуска")
                }
            }
        }
    }

    private fun scan() {
        if (!ready || worldQueue.holdsAutomatic || engine.busy || engine.manualPending || engine.writeBlocker != null) return
        val now = System.currentTimeMillis()
        nextRelease = !nextRelease
        for (release in listOf(nextRelease, !nextRelease)) {
            if (release && (!landsListening || !plugin.server.pluginManager.isPluginEnabled("Lands"))) continue
            val ledger = if (release) unclaimed else wilderness
            for (id in ledger.candidates(32)) {
                val world = Bukkit.getWorld(id.world) ?: continue
                val rule = settings.rule(world) ?: continue
                val delay = if (release) rule.unclaim else rule.inactivity
                if (!due(ledger.last(id), delay, now) || !world.isChunkLoaded(id.x, id.z)) continue
                if (wilderness.hold(id, rule.inactivity, now) != null) continue
                if (!release && rule.unclaim > 0 && unclaimed.last(id) != null) continue
                val reference = findWorld(rule.reference) ?: continue
                if (!ledger.beginAttempt(id, now)) continue
                engine.automatic(Selection(id.world, reference.uid, RegenArea.chunk(id.x, id.z)))
                return
            }
        }
    }

    private fun forget(id: ChunkId) {
        wilderness.forget(id)
        unclaimed.forget(id)
    }

    @EventHandler(priority = EventPriority.MONITOR)
    fun loaded(event: WorldLoadEvent) {
        if (ready && (settings.rule(event.world)?.inactivity ?: 0) > 0) {
            wilderness.watch(event.world.uid, System.currentTimeMillis())
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    fun quit(event: PlayerQuitEvent) = engine.disconnect(event.player.uniqueId)

    private fun activity(world: World, x: Int, z: Int, actor: java.util.UUID?) {
        val id = ChunkId(world.uid, x shr 4, z shr 4)
        engine.changed(id, actor)
        cancelHint?.invoke(id)
        val rule = settings.rule(world) ?: return
        if (!ready) {
            early.add(id)
            return
        }
        unclaimed.forget(id)
        if (rule.inactivity > 0) wilderness.touch(id, System.currentTimeMillis())
    }

    fun closeAsync(): CompletableFuture<Void> {
        // Hot unloads can leave live players outside our observation window.
        val clean = ready && plugin.server.isStopping
        ready = false
        val queue = worldQueue.closeAsync()
        return CompletableFuture.allOf(queue, engine.closeAsync(), wilderness.closeAsync(clean, queue),
            unclaimed.closeAsync(clean), references.closeAsync())
    }
}
