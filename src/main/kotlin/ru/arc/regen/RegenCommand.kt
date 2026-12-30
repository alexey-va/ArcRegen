package ru.arc.regen

import org.bukkit.entity.EntityType
import org.bukkit.entity.Player

internal val CONFIRM_COMMAND = Regex("/arcregen apply [0-9a-f]{12}( --force)?")
internal const val CLAIMS_ONLY = "--claims-only"

// Each flag names exactly one entity type. Do not infer permission for a whole
// Bukkit interface (for example Vehicle also includes pigs and chest minecarts).
internal val queueEntityFlags by lazy {
    val types = listOf(
        EntityType.PIG, EntityType.HORSE, EntityType.DONKEY, EntityType.MULE,
        EntityType.SKELETON_HORSE, EntityType.ZOMBIE_HORSE, EntityType.LLAMA, EntityType.TRADER_LLAMA,
        EntityType.CAMEL, EntityType.CAMEL_HUSK, EntityType.STRIDER, EntityType.HAPPY_GHAST,
        EntityType.NAUTILUS, EntityType.ZOMBIE_NAUTILUS, EntityType.VILLAGER, EntityType.WANDERING_TRADER,
        EntityType.MINECART, EntityType.CHEST_MINECART, EntityType.FURNACE_MINECART, EntityType.HOPPER_MINECART,
        EntityType.TNT_MINECART, EntityType.SPAWNER_MINECART, EntityType.COMMAND_BLOCK_MINECART,
        EntityType.ARMOR_STAND, EntityType.ITEM_FRAME, EntityType.GLOW_ITEM_FRAME, EntityType.PAINTING,
        EntityType.LEASH_KNOT, EntityType.BLOCK_DISPLAY, EntityType.ITEM_DISPLAY, EntityType.TEXT_DISPLAY,
        EntityType.INTERACTION,
    ) + EntityType.entries.filter { it.name.endsWith("_BOAT") || it.name.endsWith("_RAFT") }
    types.associateBy {
        val name = it.name.lowercase().replace('_', '-')
        "--allow-" + name + if (name.endsWith('s')) "es" else "s"
    }
}

private val radiusNames = listOf("r", "radius")
private val radii = 0..RegenArea.MAX_RADIUS
private val radiusArguments = radii.map(Int::toString)

private fun String.isRadius() = toIntOrNull()?.let { it in radii } == true

private fun radiusSuggestions(args: Array<out String>, flags: List<String>): List<String> = when {
    args.size == 2 || args.size == 5 -> if (args.last().isEmpty()) {
        listOf("0", "1", "2", "3", "5", "10", RegenArea.MAX_RADIUS.toString())
    } else radiusArguments
    args.size == 3 && args[1].isRadius() -> flags
    args.size in 6..7 && args[4].isRadius() && (args.size == 6 || !args[5].startsWith("--")) -> flags
    else -> emptyList()
}

internal fun suggestions(args: Array<out String>, canForce: Boolean): List<String> {
    val part = args.lastOrNull().orEmpty()
    val choices = when {
        args.size <= 1 -> listOf("r", "radius", "check", "preview", "area", "region", "apply", "status", "admin", "debug", "cancel", "queue", "reload", "help")
        args[0] == "queue" && args.size == 2 -> listOf("status", "fill", "pause", "resume")
        args.size >= 5 && args[0] == "queue" && args[1] == "resume" -> when {
            args.size == 5 -> queueEntityFlags.keys + CLAIMS_ONLY
            CLAIMS_ONLY in args -> emptyList()
            else -> queueEntityFlags.keys.filterNot { it in args.dropLast(1) }
        }
        args[0].lowercase() in radiusNames ->
            radiusSuggestions(args, if (canForce) listOf("--force", "--now") else listOf("--now"))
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

internal fun playerSuggestions(args: Array<out String>, canForce: Boolean): List<String> {
    val part = args.lastOrNull().orEmpty()
    val name = args.firstOrNull().orEmpty().lowercase()
    val force = if (canForce) listOf("--force") else emptyList()
    val choices = when {
        args.size <= 1 && part.isEmpty() -> listOf("0", "1", "2") + force
        args.size <= 1 -> radiusArguments + force +
            radiusNames + listOf("status", "admin", "cancel")
        name in radiusNames -> radiusSuggestions(args, force)
        args.size == 2 && args[0].isRadius() -> force
        else -> emptyList()
    }
    return choices.filter { it.startsWith(part, ignoreCase = true) }
}

internal const val ADMIN = "arcregen.admin"
internal const val FORCE = "arcregen.force"

internal fun Player.mayRestore(force: Boolean) = hasPermission(ADMIN) && (!force || hasPermission(FORCE))

internal data class RegenCommand(
    val action: String, val args: List<String>, val force: Boolean, val now: Boolean,
    val allowedEntities: Set<EntityType> = emptySet(),
    val claimsOnly: Boolean = false,
) {
    companion object {
        fun parsePlayer(input: Array<out String>, label: String = "regen"): RegenCommand {
            val legacy = label.substringAfter(':').equals("arcregen", ignoreCase = true)
            if (legacy && input.isEmpty()) return parse(input)
            val first = input.firstOrNull()
            if (first == null || first == "--force" && input.size == 1) {
                val force = first != null
                return RegenCommand("radius", listOf("radius", "0"), force = force, now = !force)
            }
            val shorthand = !first.startsWith("--") && first.firstOrNull()?.let { it.isDigit() || it in "+-" } == true
            val command = parse(if (shorthand) arrayOf("radius", *input) else input)
            if (command.action != "radius") return command

            val args = command.args
            val local = args.size == 2
            require(local || (!shorthand && args.size in 5..6)) { "Используйте /regen [радиус] [--force]" }
            if (!local) return command
            // The old /arcregen r N syntax used to be a preview. Do not silently turn it into a write.
            val immediate = !command.force && (!legacy || shorthand || command.now)
            return command.copy(args = listOf(args[0].lowercase(), args[1]), now = immediate)
        }

        fun parse(input: Array<out String>): RegenCommand {
            val name = input.firstOrNull()?.lowercase() ?: "status"
            val action = if (name == "r") "radius" else name
            val flags = input.filter { it.startsWith("--") }
            if (action == "queue" && input.getOrNull(1).equals("resume", true) && flags.isNotEmpty()) {
                require(input.size == 4 + flags.size && input.drop(4) == flags) {
                    "/arcregen queue resume <мир> <номер> [--allow-… | $CLAIMS_ONLY]"
                }
                if (flags.singleOrNull() == CLAIMS_ONLY) {
                    return RegenCommand(action, input.take(4), force = false, now = false, claimsOnly = true)
                }
                require(CLAIMS_ONLY !in flags) { "$CLAIMS_ONLY используется отдельно" }
                val allowed = flags.map { requireNotNull(queueEntityFlags[it]) { "Неизвестный флаг очереди $it" } }.toSet()
                require(allowed.size == flags.size) { "Не повторяйте флаги очереди" }
                return RegenCommand(action, input.take(4), force = false, now = false, allowedEntities = allowed)
            }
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
            val args = input.dropLast(flags.size)
            if (action == "radius" && (args.size == 2 || args.size in 5..6)) {
                require(args[if (args.size == 2) 1 else 4].isRadius()) { RegenArea.RADIUS_HINT }
            }
            return RegenCommand(action, args, flag == "--force", flag == "--now")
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

    fun protects(id: ChunkId): Boolean {
        prune()
        return byOwner.values.any { it.selection.contains(id) }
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
        val plan = checkNotNull(get(owner)?.takeIf { it.repeatCommand == null && it.valid(owner, token) }) { "Нужен действующий код вашей проверки" }
        require(plan.selection.force == force) {
            if (plan.selection.force) "Опасная операция. Подтвердите с --force"
            else "Проверка выполнена без --force. Повторите её для обхода защиты"
        }
        return plan
    }

    fun touch(id: ChunkId, actor: java.util.UUID? = null) {
        for (plan in byOwner.values) {
            // The confirming admin may still be digging. Inventory events and other people
            // always invalidate affected chunks. The active write has its own live guards.
            if (plan.recalculateTerrain && id.world == plan.selection.target && actor?.toString() == plan.owner) continue
            plan.touch(id)
        }
    }
    fun drop(owner: String) = byOwner.remove(owner) != null
    fun clear() = byOwner.clear()
}
