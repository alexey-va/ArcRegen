package ru.arc.regen

import net.kyori.adventure.text.event.ClickEvent
import net.kyori.adventure.text.format.NamedTextColor
import org.bukkit.command.Command
import org.bukkit.command.CommandSender
import org.bukkit.command.ConsoleCommandSender
import org.bukkit.command.RemoteConsoleCommandSender
import org.bukkit.command.TabExecutor
import org.bukkit.entity.Player
import ru.arc.text.LocaleCatalog
import ru.arc.text.LocalizedMiniMessage
import java.util.logging.Level
import java.util.logging.Logger

internal fun CommandSender.localConsole() = this is ConsoleCommandSender && this !is RemoteConsoleCommandSender

internal class RegenCommands(
    private val version: String,
    private val state: RegenActivity,
    private val logger: Logger,
    private val handle: (CommandSender, String, Array<out String>, (String) -> Unit) -> Unit,
) : TabExecutor {
    private val messages = LocalizedMiniMessage(mapOf("ru" to object : LocaleCatalog {
        override fun scalar(path: String) = when (path) {
            "prefix" -> ""
            "result" -> "<aqua>ArcRegen</aqua> <gray><detail></gray>"
            else -> null
        }
        override fun lines(path: String): List<String>? = null
    }), { "ru" })

    private fun CommandSender.admin() = localConsole() ||
        this is Player && isOnline && mayRestore(false) && !state.settings.consoleOnly

    override fun onTabComplete(sender: CommandSender, command: Command, alias: String, args: Array<out String>): List<String> {
        if (sender.localConsole()) return suggestions(args, true)
        if (args.firstOrNull().equals("debug", true)) return emptyList()
        if (sender is RemoteConsoleCommandSender) {
            return suggestions(args, true).filterNot { it == "admin" || it == "debug" }
        }
        if (sender !is Player || !sender.admin()) return emptyList()
        return playerSuggestions(args, sender.mayRestore(true))
    }

    override fun onCommand(sender: CommandSender, command: Command, label: String, args: Array<out String>): Boolean {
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
        val action = args.firstOrNull()?.lowercase()
        try {
            when (action) {
                "debug" -> when {
                    !sender.localConsole() -> reply("Нет доступа")
                    args.size != 1 -> reply("/arcregen debug")
                    else -> debug(::reply)
                }
                "admin" -> when {
                    !sender.admin() -> reply("Нет доступа")
                    args.size != 1 -> reply("/arcregen admin")
                    else -> summary(sender, ::reply)
                }
                else -> handle(sender, label, args, ::reply)
            }
        } catch (failure: Exception) {
            val diagnostic = action == "debug" || action == "admin"
            if (diagnostic || failure.cause != null) logger.log(Level.WARNING, "Command failed", failure)
            reply(if (diagnostic) "Сводка недоступна" else failure.message ?: "Не удалось выполнить команду")
        }
        return true
    }

    private fun summary(sender: CommandSender, reply: (String) -> Unit) {
        if (!state.ready) return reply("Идёт загрузка")
        val history = when (state.engine.writeBlocker) {
            null -> "История блоков доступна"
            HISTORY_BUSY -> "Ждём записи истории"
            else -> "Запись истории отключена"
        }
        reply(history)
        reply(state.worldQueue.summary() ?: state.engine.progress() ?: "Активных заданий нет")
        reply("/arcregen status — ход задания")
        if (sender.localConsole() && state.settings.managedVanilla) reply("/arcregen queue status — очередь чанков")
    }

    private fun debug(reply: (String) -> Unit) {
        val settings = state.settings
        reply("version=$version ready=${state.ready} rules=${settings.rules.size} managedVanilla=${settings.managedVanilla} " +
            "tracked=${if (state.ready) state.tracked else "unavailable"} maxRadius=${RegenArea.MAX_RADIUS} " +
            "requireLands=${settings.requireLands} requireWorldGuard=${settings.requireWorldGuard}")
        reply("запись доступна=${state.ready && state.engine.writeBlocker == null}, ${state.engine.debug()}")
        reply(if (state.ready) state.worldQueue.debug() else "queue=unavailable")
    }
}
