package ru.arc.regen

import net.coreprotect.CoreProtect
import net.coreprotect.CoreProtectAPI
import net.coreprotect.bukkit.BukkitAdapter
import net.coreprotect.config.Config
import net.coreprotect.config.ConfigHandler
import net.coreprotect.consumer.Consumer
import net.coreprotect.consumer.Queue
import net.coreprotect.model.BlockGroup
import net.coreprotect.paper.PaperAdapter
import org.bukkit.Chunk
import org.bukkit.block.Block
import org.bukkit.block.BlockState
import org.bukkit.block.Container
import org.bukkit.block.Sign
import org.bukkit.block.data.BlockData
import org.bukkit.loot.Lootable
import org.bukkit.plugin.Plugin
import java.lang.invoke.MethodHandles
import java.lang.invoke.MethodType
import java.util.logging.Level
import java.util.logging.Logger

internal const val HISTORY_UNAVAILABLE = "Запись остановлена. Проверьте CoreProtect и api-enabled, затем перезапустите ArcRegen"
internal const val HISTORY_BUSY = "Ожидание записи CoreProtect. Проверьте /co status и повторите после снятия паузы или разгрузки очереди"

// Keep previews, activity tracking and diagnostics available even if the provider failed to load.
internal fun openHistory(plugin: Plugin): BlockHistory? {
    val provider = plugin.server.pluginManager.getPlugin("CoreProtect")
    if (provider != null) {
        try {
            Class.forName("net.coreprotect.CoreProtectAPI", false, plugin.javaClass.classLoader)
            return BlockHistory.connect(provider, plugin.logger)
        } catch (failure: Exception) {
            plugin.logger.log(Level.SEVERE, HISTORY_UNAVAILABLE, failure)
        } catch (failure: LinkageError) {
            plugin.logger.log(Level.SEVERE, HISTORY_UNAVAILABLE, failure)
        }
    } else plugin.logger.severe(HISTORY_UNAVAILABLE)
    return null
}

/** Synchronous snapshots on the owning thread. CoreProtect owns the asynchronous database queue. */
internal class BlockHistory(
    private val provider: Plugin, private val api: CoreProtectAPI, private val logger: Logger,
    private val verifiedQueue: Boolean = false,
    private val persistenceHalted: () -> Boolean = { false },
) {
    private var removals = 0L
    private var placements = 0L
    @Volatile private var failures = 0L
    private var lastFailure = "—"
    // At most the current batch: a rejection latches the writer off until restart.
    private val rejected = mutableSetOf<Block>()
    val healthy get() = failures == 0L
    private val accepting get() = provider.isEnabled && api.isEnabled && !persistenceHalted()
    val ready get() = healthy && accepting
    val congested get() = verifiedQueue && HistoryQueue.busy

    fun status() = "CoreProtect=$ready, u:$ACTOR, принято с запуска — удалений=$removals, установок=$placements, " +
        "ошибок=$failures, последняя=$lastFailure" + if (verifiedQueue) ", очередь CoreProtect=${HistoryQueue.pending}" else ""

    fun edit(block: Block, change: Change<BlockData>, snapshot: BlockState? = null, write: () -> Unit) {
        val old = snapshot ?: if (change.before.material.isAir) null else block.state
        if (snapshot != null) {
            check(verifiedQueue) { "Для замены табличек и контейнеров требуется CoreProtect 23.2 или 25.0" }
            HistoryQueue.checkSettings(snapshot)
        }
        write()
        val actual = block.blockData
        if (!actual.sameState(change.after)) {
            logger.warning("block_write_failed at ${block.world.name} ${block.x} ${block.y} ${block.z}, " +
                "expected=${change.after.asString}, actual=${actual.asString}")
            error("block_write_failed")
        }
        record(block, old, change.after)
    }

    fun batch(chunk: Chunk, changes: List<Change<BlockData>>, start: Int, end: Int, write: () -> Unit) {
        val old = Array(end - start) { i ->
            val c = changes[start + i]
            if (c.before.material.isAir) null else chunk.getBlock(c.x, c.y, c.z).state
        }
        var complete = true
        try {
            write()
        } finally {
            // A failed FAWE close can still flush part of a batch. Verify every position before undo.
            for (i in start until end) {
                val c = changes[i]
                val block = chunk.getBlock(c.x, c.y, c.z)
                if (block.blockData.sameState(c.after)) record(block, old[i - start], c.after)
                else complete = false
            }
        }
        check(complete) { "FAWE did not apply the verified batch" }
    }

    private fun record(block: Block, old: BlockState?, after: BlockData) {
        // A lone compensation for a rejected first event would itself create a phantom on /co rollback.
        if (rejected.isNotEmpty() && block in rejected) return
        if (old != null) {
            if (!submit("logRemoval") { api.logRemoval(ACTOR, old) }) {
                rejected.add(block)
                return
            }
            removals++
            if (verifiedQueue && (old is Sign || old is Container)) submit("blockEntity") {
                HistoryQueue.details(ACTOR, old)
                true
            }
        }
        if (!after.material.isAir) {
            if (submit("logPlacement") { api.logPlacement(ACTOR, block.state) }) placements++
            else if (old == null) rejected.add(block)
        }
    }

    // Let the engine account for an already-applied write before failing the step and compensating.
    // A logger failure must never prevent a guarded undo.
    private inline fun submit(operation: String, send: () -> Boolean): Boolean {
        try {
            check(accepting && send() && accepting) { "CoreProtect rejected block history" }
            return true
        } catch (failure: Exception) {
            failed(operation, failure)
        } catch (failure: LinkageError) {
            failed(operation, failure)
        }
        return false
    }

    private fun failed(operation: String, failure: Throwable) {
        lastFailure = operation + "/" + failure.javaClass.simpleName
        if (++failures == 1L) logger.log(Level.SEVERE, "CoreProtect $lastFailure. $HISTORY_UNAVAILABLE", failure)
    }

    companion object {
        private const val ACTOR = "#ArcRegen"

        fun connect(provider: Plugin, logger: Logger): BlockHistory {
            check(provider is CoreProtect && provider.isEnabled)
            val api = provider.api
            val version = api.APIVersion()
            check(version >= 11 && api.isEnabled)
            val verified = supportsHistoryQueue(provider.pluginMeta.version, version)
            // API 13 can report success after its consumer has permanently stopped accepting events.
            // Resolve once, only for the tested release. 23.2 does not have this method.
            val halted = if (verified && version == 13) MethodHandles.publicLookup().findStatic(
                Consumer::class.java, "isPersistenceHalted", MethodType.methodType(java.lang.Boolean.TYPE),
            ) else null
            logger.info("CoreProtect API $version — u:$ACTOR, verifiedQueue=$verified")
            return BlockHistory(provider, api, logger, verified) { halted != null && halted.invokeExact() as Boolean }
        }
    }
}

internal fun supportsHistoryQueue(version: String, api: Int): Boolean =
    version == "23.2" && api == 11 || version == "25.0" && api == 13

// Only use the tested consumer hooks after a verified change. The location overload reads the
// inventory before a write can fail, and the block API alone does not capture sign text.
private object HistoryQueue : Queue() {
    val pending get() = Consumer.getConsumerSize(0) + Consumer.getConsumerSize(1)
    // Two full replacements at the default 8192-block cap. Finish the current chunk before waiting.
    val busy get() = ConfigHandler.pauseConsumer || !ConfigHandler.databaseReachable || pending >= 32_768

    fun checkSettings(old: BlockState) {
        val config = Config.getConfig(old.world)
        if (old is Sign) check(config.SIGN_TEXT) { "Включите sign-text в CoreProtect" }
        if (old is Container && hasContents(old)) {
            check(config.ITEM_TRANSACTIONS && old.type in BlockGroup.CONTAINERS) { "Проверьте item-transactions в CoreProtect" }
        }
    }

    private fun hasContents(old: Container) = old.type !in BlockGroup.SHULKER_BOXES &&
        !(old is Lootable && old.hasLootTable()) && !old.snapshotInventory.isEmpty

    fun details(actor: String, old: BlockState) {
        if (old is Container && hasContents(old)) {
            // The consumer merges stacks in place. Keep the engine's rollback snapshot untouched.
            queueContainerBreak(actor, old.location, old.type, old.snapshotInventory.contents.map { it?.clone() }.toTypedArray())
        } else if (old is Sign) {
            val adapter = BukkitAdapter.ADAPTER
            val text = Array(8) { PaperAdapter.ADAPTER.getLine(old, it) }
            // Same action, side and time offset as the supported BlockBreakListener versions.
            queueSignText(actor, old.location, 0, adapter.getColor(old, true), adapter.getColor(old, false),
                adapter.isGlowing(old, true), adapter.isGlowing(old, false), adapter.isWaxed(old), true,
                text[0], text[1], text[2], text[3], text[4], text[5], text[6], text[7], 5)
        }
    }
}
