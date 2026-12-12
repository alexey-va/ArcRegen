package ru.arc.regen

import org.bukkit.Bukkit
import org.bukkit.command.CommandSender
import org.bukkit.command.ConsoleCommandSender
import org.bukkit.entity.Player
import org.bukkit.plugin.java.JavaPlugin
import ru.arc.config.EmptyConfig
import ru.arc.core.PaperArcRuntime
import ru.arc.logging.ArcLogging
import ru.arc.logging.LoggingConfigSource
import ru.arc.logging.paper.PaperLoggingPlatform
import ru.arc.observability.RuntimeHealthContribution
import ru.arc.observability.RuntimeHealthState
import ru.arc.paper.runtime.PaperPluginHotload
import ru.arc.paper.runtime.PaperPluginRuntime
import ru.arc.text.LocaleCatalog
import ru.arc.text.LocalizedMiniMessage
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.logging.Level

class ArcRegenPlugin : JavaPlugin() {
    private var runtime: PaperPluginRuntime? = null
    private var activity: RegenActivity? = null
    private var drain: CompletableFuture<*> = CompletableFuture.completedFuture(Unit)
    private val hotload = PaperPluginHotload(this, ::stopRuntime)
    private val messages = LocalizedMiniMessage(mapOf("ru" to object : LocaleCatalog {
        override fun scalar(path: String) = when (path) {
            "prefix" -> ""
            "result" -> "<aqua>ArcRegen</aqua> <gray><detail></gray>"
            else -> null
        }
        override fun lines(path: String): List<String>? = null
    }), { "ru" })

    override fun onEnable() {
        check(drain.isDone && !drain.isCompletedExceptionally) { "Previous ArcRegen session has not drained" }
        hotload.beginGeneration()
        hotload.register()
        PaperArcRuntime.installScheduling(this)
        ArcLogging.install(PaperLoggingPlatform("ArcRegen", "ArcRegen"), LoggingConfigSource { EmptyConfig })
        val lifecycle = PaperPluginRuntime(this, "arc-regen")
        runtime = lifecycle
        lifecycle.start("version" to pluginMeta.version)
        try {
            saveDefaultConfig()
            reloadConfig()
            val settings = RegenSettings.read(config)
            val state = RegenActivity(this, lifecycle.tasks, settings)
            activity = state
            lifecycle.registerHealth("regeneration") {
                RuntimeHealthContribution(state = if (state.ready) RuntimeHealthState.UP else RuntimeHealthState.STARTING)
            }
            lifecycle.reportHealthEvery(1200L)
            checkNotNull(getCommand("arcregen")).setExecutor { sender, _, _, args ->
                fun reply(message: String) {
                    sender.sendMessage(messages.render("result", null, mapOf("detail" to messages.literal(message))))
                }
                try {
                    check(state.ready && activity === state) { "Дождитесь загрузки ArcRegen" }
                    handle(sender, args, settings, state, ::reply)
                } catch (failure: Exception) {
                    if (failure.cause != null) logger.log(Level.WARNING, "Command failed", failure)
                    reply(failure.message ?: "Не удалось выполнить команду")
                }
                true
            }
            state.start({ lifecycle.ready("worlds" to settings.rules.size) }, { fail(lifecycle, it) })
        } catch (failure: Throwable) {
            fail(lifecycle, failure)
        }
    }

    private fun handle(
        sender: CommandSender, args: Array<out String>, settings: RegenSettings, state: RegenActivity, reply: (String) -> Unit,
    ) {
        val owner = when (sender) {
            is Player -> sender.uniqueId.toString()
            is ConsoleCommandSender -> "console"
            else -> error("Команда доступна из консоли или от игрока")
        }
        fun world(name: String) = checkNotNull(findWorld(name)) { "Мир $name не загружен или имя неоднозначно" }
        val engine = state.engine
        when (args.firstOrNull()?.lowercase() ?: "status") {
            "status" -> {
                val rules = settings.rules.count { it.inactivity > 0 || it.unclaim > 0 }
                reply("автоматических правил=$rules, в журнале=${state.tracked}, занят=${engine.busy}. " +
                    "Последнее задание — ${engine.last.substringBefore(". Подтвердить")}")
            }
            "prepare" -> {
                require(args.size == 3) { "/arcregen prepare <мир> <новый_эталон>" }
                check(!engine.busy) { "Выполняется другое задание" }
                state.prepare(world(args[1]), args[2], reply)
            }
            "preview" -> {
                require(args.size in 4..5) { "/arcregen preview <мир> <чанк_X> <чанк_Z> [эталон]" }
                val target = world(args[1])
                val rule = settings.rule(target)
                val name = args.getOrNull(4) ?: rule?.reference ?: error("Укажите отдельный мир-эталон")
                val reference = world(name)
                require(rule == null || reference.matchesWorld(rule.reference)) { "У мира уже указан другой эталон" }
                val x = args[2].toIntOrNull() ?: error("Нужен номер чанка X")
                val z = args[3].toIntOrNull() ?: error("Нужен номер чанка Z")
                engine.preview(Selection(ChunkId(target.uid, x, z), reference.uid), owner, reply)
            }
            "apply" -> {
                require(args.size == 2) { "/arcregen apply <код из preview>" }
                engine.apply(owner, args[1], reply)
            }
            else -> reply("Команды — status, prepare, preview, apply")
        }
    }

    private fun fail(lifecycle: PaperPluginRuntime, failure: Throwable) {
        if (runtime !== lifecycle) return
        lifecycle.health.markDown()
        lifecycle.emitHealth()
        logger.log(Level.SEVERE, "ArcRegen disabled", failure)
        server.pluginManager.disablePlugin(this)
    }

    private fun stopRuntime(): Map<String, CompletionStage<*>> {
        check(Bukkit.isPrimaryThread())
        runtime?.let { lifecycle ->
            runtime = null
            hotload.retireGameplayRegistrations()
            activity?.let { drain = it.closeAsync() }
            activity = null
            lifecycle.close()
        }
        return mapOf("terrain-and-activity" to drain)
    }

    override fun onDisable() {
        hotload.prepare()
        hotload.close()
    }
}
