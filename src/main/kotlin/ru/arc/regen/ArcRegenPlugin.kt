package ru.arc.regen

import net.kyori.adventure.text.event.ClickEvent
import net.kyori.adventure.text.format.NamedTextColor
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
            val supported = if (configured.rules.any { it.expireContainers } &&
                !ContainerEdits.supportsExpiry(server.minecraftVersion)) {
                logger.warning("Container replacement is unverified on ${server.minecraftVersion}. Keeping container protection.")
                configured.copy(rules = configured.rules.map { it.copy(expireContainers = false) })
            } else configured
            val state = RegenActivity(this, lifecycle.tasks, supported)
            val settings = state.settings
            activity = state
            lifecycle.registerHealth("regeneration") {
                RuntimeHealthContribution(state = when {
                    !state.ready -> RuntimeHealthState.STARTING
                    !state.engine.historyHealthy -> RuntimeHealthState.DEGRADED
                    else -> RuntimeHealthState.UP
                })
            }
            lifecycle.reportHealthEvery(1200L)
            val command = checkNotNull(getCommand("arcregen"))
            command.setTabCompleter { sender, _, _, args ->
                if (sender is Player && (settings.consoleOnly || !sender.mayRestore(false))) emptyList()
                else if (sender is Player) playerSuggestions(args, sender.mayRestore(true))
                else suggestions(args, true)
            }
            command.setExecutor { sender, _, label, args ->
                fun reply(message: String) {
                    val rendered = messages.render("result", null, mapOf("detail" to messages.literal(message)))
                    if (sender is Player && CONFIRM_COMMAND.matches(message)) {
                        sender.sendMessage(rendered.clickEvent(ClickEvent.suggestCommand(message)))
                    } else if (sender is Player && message.startsWith("Опасно!")) {
                        val warning = net.kyori.adventure.text.Component.text(message, NamedTextColor.RED)
                        val suggested = message.substringAfterLast("Повторите ", "")
                        sender.sendMessage(if (suggested.startsWith("/") && suggested.endsWith(" --force"))
                            warning.clickEvent(ClickEvent.suggestCommand(suggested)) else warning)
                    } else sender.sendMessage(rendered)
                }
                try {
                    if (args.firstOrNull().equals("debug", ignoreCase = true)) {
                        check(sender is ConsoleCommandSender || sender is RemoteConsoleCommandSender ||
                            sender is Player && !settings.consoleOnly && sender.mayRestore(false)) { "Нет доступа" }
                        require(args.size == 1) { "/arcregen debug" }
                        reply("${pluginMeta.version}, запись доступна=${state.ready && state.engine.writeBlocker == null}, ${state.engine.debug()}")
                        if (state.ready && state.worldQueue.holdsAutomatic) reply(state.worldQueue.status())
                        return@setExecutor true
                    }
                    check(state.ready && activity === state) { "Дождитесь загрузки ArcRegen" }
                    handle(sender, label, args, configured, state, ::reply)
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
        sender: CommandSender, label: String, input: Array<out String>, configured: RegenSettings, state: RegenActivity, reply: (String) -> Unit,
    ) {
        val settings = state.settings
        val command = if (sender is Player) RegenCommand.parsePlayer(input, label) else RegenCommand.parse(input)
        val args = command.args
        val owner = when (sender) {
            is ConsoleCommandSender -> "console"
            is RemoteConsoleCommandSender -> "remote-console"
            is Player -> {
                check(!settings.consoleOnly) { "На этом сервере команды доступны только из консоли" }
                check(sender.mayRestore(command.force)) { if (command.force) "Нужно право $FORCE" else "Нужно право $ADMIN" }
                sender.uniqueId.toString()
            }
            else -> error("Команда доступна из консоли или от игрока")
        }
        fun world(name: String) = checkNotNull(findWorld(name)) { "Мир $name не загружен или имя неоднозначно" }
        fun target(value: org.bukkit.World = world(args[1])) = value.also {
            check(!settings.boundOnly || settings.rule(it) != null) { "Мир ${it.name} отсутствует в списке разрешённых" }
        }
        fun coordinate(index: Int) = args[index].toIntOrNull() ?: error("Нужна целая координата, получено ${args[index]}")
        val engine = state.engine
        when (val action = command.action) {
            "reload" -> {
                check(sender is ConsoleCommandSender) { "Скорость очереди меняет консоль сервера" }
                require(args.size == 1) { "/arcregen reload" }
                check(configured.managedVanilla) { "Для очереди нужна управляемая пара Vanilla" }
                // Compare with the file before platform fallbacks and managed reference selection.
                state.worldQueue.reloadSpeed(configured, reply)
            }
            "queue" -> {
                check(sender is ConsoleCommandSender) { "Очередью управляет консоль сервера" }
                state.worldQueue.command(args, command.allowedEntities, command.claimsOnly, reply)
            }
            "status" -> {
                if (sender is Player) {
                    engine.playerStatus(owner, state.worldQueue.playerStatus(), reply)
                    return
                }
                val rules = settings.rules.count { it.inactivity > 0 || it.unclaim > 0 }
                val manual = if (settings.boundOnly) settings.rules.joinToString { it.target } else "доступные миры"
                val timers = settings.rules.filter { it.inactivity > 0 }.joinToString { rule ->
                    "${rule.target}=${rule.inactivity / 3_600_000} ч" + if (rule.expireContainers) " с контейнерами" else " без замены контейнеров"
                }
                val detail = if (timers.isEmpty()) "" else "Защита после действия — $timers. "
                reply("Ручной режим — $manual, автоматических правил=$rules, в журнале=${state.tracked}. " + detail + engine.status(owner))
                if (state.worldQueue.holdsAutomatic) reply(state.worldQueue.status())
                engine.prompt(owner, reply)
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
            "preview", "area", "region", "radius" -> {
                val radius = action == "radius"
                val here = radius && args.size == 2
                val end = when {
                    here -> 2
                    radius -> 5
                    action == "area" -> 6
                    else -> 4
                }
                require(args.size in end..end + 1) { syntax(action) }
                val location = if (here) {
                    require(sender is Player) { syntax("radius") }
                    sender.location
                } else null
                val selected = if (location != null) target(location.world) else target()
                val rule = settings.rule(selected)
                val name = args.getOrNull(end) ?: rule?.reference ?: error("Укажите отдельный мир-эталон")
                val reference = world(name)
                require(rule == null || reference.matchesWorld(rule.reference)) { "У мира уже указан другой эталон" }
                val area = when (action) {
                    "area" -> RegenArea.area(coordinate(2), coordinate(3), coordinate(4), coordinate(5))
                    "region" -> RegenArea.region(coordinate(2), coordinate(3))
                    "radius" -> if (location != null) RegenArea.radius(location.blockX, location.blockZ, coordinate(1))
                        else RegenArea.radius(coordinate(2), coordinate(3), coordinate(4))
                    else -> RegenArea.chunk(coordinate(2), coordinate(3))
                }
                val selection = Selection(selected.uid, reference.uid, area, command.force, radius)
                when {
                    command.now -> engine.immediate(selection, owner, reply)
                    sender is Player && radius && (command.force || here) -> {
                        val repeat = "/$label " + input.joinToString(" ")
                        engine.confirmOrPreview(selection, owner, repeat, reply)
                    }
                    else -> engine.preview(selection, owner, reply)
                }
            }
            "apply" -> {
                require(args.size == 2) { "/arcregen apply <код> [--force]" }
                engine.apply(owner, args[1], command.force, reply)
            }
            "cancel" -> {
                require(args.size == 1) { "/arcregen cancel" }
                reply(engine.cancel(owner))
            }
            "check" -> {
                require(args.size == 4) { "/arcregen check <мир> <блок_X> <блок_Z>" }
                val target = target()
                val x = coordinate(2)
                val z = coordinate(3)
                val selection = RegenArea.area(x, z, x, z)
                reply(engine.checkClaims(target, selection.chunk(target.uid, 0)))
            }
            else -> {
                if (sender is Player) {
                    reply(if (sender.mayRestore(true)) "/regen [радиус] · с обходом — повторите с --force"
                        else "/regen [радиус] · от 0 до 15 чанков")
                    return
                }
                listOf("radius", "preview", "area", "region").forEach { reply(syntax(it)) }
                reply("--force обходит срок и приваты")
                reply("/arcregen apply <код> --force")
                reply("/arcregen apply <код> — применить план")
                reply("/arcregen status или /arcregen cancel")
                reply("/arcregen debug — состояние записи в CoreProtect")
                reply("/arcregen check <мир> <X> <Z> — по блоку")
                reply("/arcregen queue status — очередь восстановления")
                reply("/arcregen queue resume <мир> <номер> $CLAIMS_ONLY — только отложенные, с защитой приватов и буфера")
                reply("/arcregen reload — перечитать скорость разовой очереди из config.yml")
            }
        }
    }

    private fun syntax(action: String) = when (action) {
        "area" -> "/arcregen area <мир> <X1> <Z1> <X2> <Z2> [эталон]"
        "region" -> "/arcregen region <мир> <регион_X> <регион_Z> [эталон]"
        "radius" -> "/arcregen radius <мир> <блок_X> <блок_Z> <радиус> [эталон]"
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
