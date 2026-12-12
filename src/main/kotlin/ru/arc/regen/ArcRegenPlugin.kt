package ru.arc.regen

import org.bukkit.Bukkit
import org.bukkit.command.CommandSender
import org.bukkit.command.ConsoleCommandSender
import org.bukkit.command.RemoteConsoleCommandSender
import org.bukkit.configuration.file.YamlConfiguration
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
            // JavaPlugin.reloadConfig swallows parser errors and may silently fall back to unlocked defaults.
            val configured = RegenSettings.read(YamlConfiguration().apply { load(dataFolder.resolve("config.yml")) })
            val settings = if (configured.rules.any { it.expireContainers } &&
                !ContainerEdits.supportsExpiry(server.minecraftVersion)) {
                logger.warning("Container replacement is unverified on ${server.minecraftVersion}. Keeping container protection.")
                configured.copy(rules = configured.rules.map { it.copy(expireContainers = false) })
            } else configured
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
            is ConsoleCommandSender -> "console"
            is RemoteConsoleCommandSender -> "remote-console"
            is Player -> {
                check(!settings.consoleOnly) { "На этом сервере команды доступны только из консоли" }
                sender.uniqueId.toString()
            }
            else -> error("Команда доступна из консоли или от игрока")
        }
        fun world(name: String) = checkNotNull(findWorld(name)) { "Мир $name не загружен или имя неоднозначно" }
        fun target() = world(args[1]).also {
            check(!settings.boundOnly || settings.rule(it) != null) { "Мир ${it.name} отсутствует в списке разрешённых" }
        }
        fun coordinate(index: Int) = args[index].toIntOrNull() ?: error("Нужна целая координата, получено ${args[index]}")
        val engine = state.engine
        when (val action = args.firstOrNull()?.lowercase() ?: "status") {
            "status" -> {
                val rules = settings.rules.count { it.inactivity > 0 || it.unclaim > 0 }
                val manual = if (settings.boundOnly) settings.rules.joinToString { it.target } else "доступные миры"
                val timers = settings.rules.filter { it.inactivity > 0 }.joinToString { rule ->
                    "${rule.target}=${rule.inactivity / 3_600_000} ч" + if (rule.expireContainers) " с контейнерами" else " без замены контейнеров"
                }
                val detail = if (timers.isEmpty()) "" else "Защита после действия — $timers. "
                reply("Ручной режим — $manual, автоматических правил=$rules, в журнале=${state.tracked}. " + detail + engine.status(owner))
            }
            "prepare" -> {
                require(args.size == 3) { "/arcregen prepare <мир> <новый_эталон>" }
                check(!engine.busy) { "Выполняется другое задание" }
                check(!settings.managedVanilla) { "Плагин управляет эталоном автоматически" }
                val target = target()
                val rule = settings.rule(target)
                require(rule == null || rule.reference.substringAfter(':') == args[2]) { "В конфигурации указан другой эталон" }
                state.prepare(target, args[2], reply)
            }
            "preview", "area", "region" -> {
                val end = if (action == "area") 6 else 4
                require(args.size in end..end + 1) { syntax(action) }
                val target = target()
                val rule = settings.rule(target)
                val name = args.getOrNull(end) ?: rule?.reference ?: error("Укажите отдельный мир-эталон")
                val reference = world(name)
                require(rule == null || reference.matchesWorld(rule.reference)) { "У мира уже указан другой эталон" }
                val area = when (action) {
                    "area" -> RegenArea.area(coordinate(2), coordinate(3), coordinate(4), coordinate(5))
                    "region" -> RegenArea.region(coordinate(2), coordinate(3))
                    else -> RegenArea.chunk(coordinate(2), coordinate(3))
                }
                engine.preview(Selection(target.uid, reference.uid, area), owner, reply)
            }
            "apply" -> {
                require(args.size == 2) { "/arcregen apply <код проверки>" }
                engine.apply(owner, args[1], reply)
            }
            "cancel" -> reply(engine.cancel(owner))
            "check" -> {
                require(args.size == 4) { "/arcregen check <мир> <блок_X> <блок_Z>" }
                val target = target()
                val x = coordinate(2)
                val z = coordinate(3)
                val selection = RegenArea.area(x, z, x, z)
                reply(engine.checkClaims(target, selection.chunk(target.uid, 0)))
            }
            else -> {
                listOf("preview", "area", "region").forEach { reply(syntax(it)) }
                reply("Сначала проверка. Затем /arcregen apply <код> или /arcregen cancel. Ход работы — /arcregen status")
                reply("Проверить приват и срок защиты без загрузки чанка — /arcregen check <мир> <блок_X> <блок_Z>")
            }
        }
    }

    private fun syntax(action: String) = when (action) {
        "area" -> "/arcregen area <мир> <блок_X1> <блок_Z1> <блок_X2> <блок_Z2> [эталон]"
        "region" -> "/arcregen region <мир> <регион_X> <регион_Z> [эталон]"
        else -> "/arcregen preview <мир> <чанк_X> <чанк_Z> [эталон]"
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
