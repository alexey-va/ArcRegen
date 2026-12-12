package ru.arc.regen

import org.bukkit.entity.Player

internal val CONFIRM_COMMAND = Regex("/arcregen apply [0-9a-f]{12}( --force)?")

internal fun suggestions(args: Array<out String>, canForce: Boolean): List<String> {
    val part = args.lastOrNull().orEmpty()
    val choices = when {
        args.size <= 1 -> listOf("r", "radius", "check", "preview", "area", "region", "apply", "status", "cancel", "help")
        args[0] in listOf("r", "radius") && args.size == 2 -> listOf("0", "1", "2", "3", "5", "10", "15")
        args[0] in listOf("r", "radius") && args.size in listOf(3, 6, 7) ->
            if (canForce) listOf("--force", "--now") else listOf("--now")
        canForce && when (args[0]) {
            "preview", "region" -> args.size in 5..6
            "area" -> args.size in 7..8
            "apply" -> args.size == 3
            else -> false
        } -> listOf("--force")
        else -> emptyList()
    }
    return choices.filter { it.startsWith(part, ignoreCase = true) }
}

internal const val ADMIN = "arcregen.admin"
internal const val FORCE = "arcregen.force"

internal fun Player.mayRestore(force: Boolean) = hasPermission(ADMIN) && (!force || hasPermission(FORCE))

internal data class RegenCommand(
    val action: String, val args: List<String>, val force: Boolean, val now: Boolean,
) {
    companion object {
        fun parse(input: Array<out String>): RegenCommand {
            val name = input.firstOrNull()?.lowercase() ?: "status"
            val action = if (name == "r") "radius" else name
            val flags = input.filter { it.startsWith("--") }
            require(flags.size <= 1 && (flags.isEmpty() || input.last() == flags.single())) {
                "Укажите только один флаг в конце команды"
            }
            val flag = flags.firstOrNull()
            when (flag) {
                null -> Unit
                "--force" -> require(action in setOf("radius", "area", "region", "preview", "apply")) {
                    "Здесь нельзя использовать --force"
                }
                "--now" -> require(action == "radius") { "--now доступен только для radius" }
                else -> error("Неизвестный флаг. Используйте --force или --now")
            }
            return RegenCommand(action, input.dropLast(flags.size), flag == "--force", flag == "--now")
        }
    }
}

/** Each sender can confirm only their own exact selection, with the original mode. */
internal class Confirmations {
    private val byOwner = mutableMapOf<String, Preview>()

    private fun prune() {
        byOwner.entries.removeIf { (owner, plan) -> !plan.valid(owner, plan.token) }
    }

    val pending: Boolean get() {
        prune()
        return byOwner.isNotEmpty()
    }

    fun save(plan: Preview) {
        prune()
        byOwner[plan.owner] = plan
    }

    fun get(owner: String): Preview? {
        prune()
        return byOwner[owner]
    }

    fun requirePlan(owner: String, token: String, force: Boolean): Preview {
        val plan = checkNotNull(get(owner)?.takeIf { it.valid(owner, token) }) { "Нужен действующий код вашей проверки" }
        require(plan.selection.force == force) {
            if (plan.selection.force) "Опасная операция. Подтвердите с --force"
            else "Проверка выполнена без --force. Повторите её для обхода защиты"
        }
        return plan
    }

    fun touch(id: ChunkId) = byOwner.values.forEach { it.touch(id) }
    fun drop(owner: String) = byOwner.remove(owner) != null
    fun clear() = byOwner.clear()
}
