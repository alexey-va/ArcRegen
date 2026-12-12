package ru.arc.regen

import org.bukkit.Bukkit
import org.bukkit.World
import org.bukkit.block.Block
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.block.BlockBreakEvent
import org.bukkit.event.block.BlockPlaceEvent
import org.bukkit.event.player.PlayerBucketEmptyEvent
import org.bukkit.event.player.PlayerBucketFillEvent
import org.bukkit.event.player.PlayerInteractEvent
import org.bukkit.plugin.java.JavaPlugin
import ru.arc.core.LifecycleTaskScope
import java.util.concurrent.CompletableFuture

internal fun World.matchesWorld(value: String) = name == value || key.toString() == value
internal fun findWorld(value: String) = Bukkit.getWorlds().singleOrNull { it.matchesWorld(value) }
internal fun due(last: Long?, delay: Long, now: Long) = delay > 0 && last != null && now - last >= delay

/** Only observed changes and confirmed releases can enter the queue. No region-file scan or implicit world creation. */
internal class RegenActivity(
    private val plugin: JavaPlugin,
    private val tasks: LifecycleTaskScope,
    private val settings: RegenSettings,
) : Listener {
    private val references = VanillaReferences(plugin.server, settings.managedVanilla)
    private val terrain = TerrainSources(plugin, settings.legacyIris)
    private val wilderness = ActivityLedger(plugin.dataPath.resolve("wilderness"))
    private val unclaimed = ActivityLedger(plugin.dataPath.resolve("unclaimed"))
    val engine = RegenEngine(plugin, tasks, settings, terrain, references, ::forget)
    private val early = mutableSetOf<ChunkId>()
    private var nextRelease = false
    private var cancelHint: ((ChunkId) -> Unit)? = null
    private var landsListening = false
    @Volatile var ready = false
        private set
    val tracked get() = wilderness.size + unclaimed.size

    fun start(onReady: () -> Unit, onFailure: (Throwable) -> Unit) {
        plugin.server.pluginManager.registerEvents(ReferenceAccess(plugin, settings), plugin)
        plugin.server.pluginManager.registerEvents(this, plugin)
        val token = tasks.token()
        val activity = wilderness.load().thenCombine(unclaimed.load()) { a, b -> a to b }
        activity.thenCombine(references.read(settings.rules)) { ab, refs -> Triple(ab.first, ab.second, refs) }.whenComplete { saved, error ->
            tasks.runSync(token) {
                if (error != null) return@runSync onFailure(error)
                try {
                    references.reopen(saved.third, settings, terrain)
                    wilderness.start(saved.first)
                    unclaimed.start(saved.second)
                    early.forEach(::forget)
                    early.clear()
                    if (settings.rules.any { it.unclaim > 0 } && plugin.server.pluginManager.isPluginEnabled("Lands")) {
                        landsListening = protectionRead(false) {
                            val release = LandsUnclaimListener(tasks) { worldId, x, z ->
                                val world = Bukkit.getWorld(worldId)
                                if (world != null && (settings.rule(world)?.unclaim ?: 0) > 0) {
                                    val id = ChunkId(worldId, x, z)
                                    engine.changed(id)
                                    wilderness.forget(id)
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
                    }
                    fun markReady() {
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
        if (engine.busy) return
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
                val reference = findWorld(rule.reference) ?: continue
                engine.automatic(Selection(id.world, reference.uid, RegenArea.chunk(id.x, id.z)))
                return
            }
        }
    }

    private fun forget(id: ChunkId) {
        wilderness.forget(id)
        unclaimed.forget(id)
    }

    private fun activity(block: Block, changed: Boolean = true) {
        val id = ChunkId(block.world.uid, block.x shr 4, block.z shr 4)
        engine.changed(id)
        cancelHint?.invoke(id)
        val rule = settings.rule(block.world) ?: return
        if (!ready) {
            early.add(id)
            return
        }
        if (!changed && wilderness.last(id) == null && unclaimed.last(id) == null) return
        unclaimed.forget(id)
        if (rule.inactivity > 0) wilderness.touch(id, System.currentTimeMillis()) else wilderness.forget(id)
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun place(event: BlockPlaceEvent) = activity(event.blockPlaced)

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun destroy(event: BlockBreakEvent) = activity(event.block)

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun pour(event: PlayerBucketEmptyEvent) = activity(event.block)

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun fill(event: PlayerBucketFillEvent) = activity(event.block)

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun use(event: PlayerInteractEvent) {
        event.clickedBlock?.let { activity(it, changed = false) }
    }

    fun closeAsync(): CompletableFuture<Void> {
        ready = false
        return CompletableFuture.allOf(engine.closeAsync(), wilderness.closeAsync(), unclaimed.closeAsync(), references.closeAsync())
    }
}
