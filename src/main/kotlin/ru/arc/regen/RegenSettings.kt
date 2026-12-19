package ru.arc.regen

import org.bukkit.World
import org.bukkit.configuration.file.FileConfiguration
import java.time.Duration

data class WorldPolicy(
    val target: String, val reference: String, val inactivity: Long, val unclaim: Long,
    val expireContainers: Boolean = false,
)

data class RegenSettings(
    val rules: List<WorldPolicy>,
    val playerRadius: Int,
    val claimRadius: Int,
    val interval: Long,
    val maxBlocks: Int,
    val maxBiomes: Int,
    val tickNanos: Long,
    val legacyIris: Boolean,
    val boundOnly: Boolean,
    val consoleOnly: Boolean,
    val managedVanilla: Boolean,
    val requireLands: Boolean,
    val requireWorldGuard: Boolean,
    val blockProviders: Set<String>,
    val adaptiveQueue: Boolean = false,
    val queueBudgetMs: Int? = null,
    val queuePrefetch: Int = 4,
) {
    fun rule(world: World) = rules.singleOrNull { it.target == world.name || it.target == world.key.toString() }

    internal fun queueSpeed() = QueueSpeed(interval, adaptiveQueue,
        queueBudgetMs?.times(1_000_000L) ?: if (adaptiveQueue) 10_000_000L else tickNanos,
        if (adaptiveQueue) queuePrefetch else 0)

    internal fun reloadedSpeed(config: FileConfiguration): QueueSpeed {
        val next = read(config)
        require(copy(interval = next.interval, adaptiveQueue = next.adaptiveQueue,
            queueBudgetMs = next.queueBudgetMs, queuePrefetch = next.queuePrefetch) == next) {
            "Изменены другие настройки. Через reload можно менять только скорость разовой очереди"
        }
        return next.queueSpeed()
    }

    companion object {
        fun read(config: FileConfiguration): RegenSettings {
            fun number(name: String, default: Int, range: IntRange): Int {
                val value = config.get(name, default)
                require(value is Int && value in range) { "Invalid $name" }
                return value
            }
            fun flag(name: String): Boolean = config.get(name, false) as? Boolean ?: error("Invalid $name")
            val providers = config.get("required-block-providers", emptyList<String>()) as? List<*>
                ?: error("required-block-providers must be a list")
            val required = providers.map {
                require(it is String && it.isNotBlank()) { "Invalid protection provider" }
                it
            }.toSet()
            val entries = config.get("worlds") as? List<*> ?: error("worlds must be a list")
            val rules = entries.map { row ->
                require(row is Map<*, *>) { "Invalid world rule" }
                fun name(key: String) = (row[key] as? String)?.takeIf { it.isNotBlank() } ?: error("Missing $key")
                fun hours(key: String): Long {
                    val value = row[key] ?: 0
                    require(value is Int && value in 0..87600) { "Invalid $key" }
                    return Duration.ofHours(value.toLong()).toMillis()
                }
                val inactivity = hours("inactivity-hours")
                val containers = if (row.containsKey("expire-containers")) row["expire-containers"] else false
                require(containers is Boolean && (!containers || inactivity > 0)) {
                    "expire-containers requires a positive inactivity-hours timer"
                }
                WorldPolicy(name("target"), name("reference"), inactivity, hours("unclaim-hours"), containers)
            }
            val targets = rules.map { it.target }
            require(targets.size == targets.distinct().size && rules.none { it.reference in targets }) {
                "Duplicate target or writable reference world"
            }
            val managed = flag("managed-vanilla")
            if (managed) {
                require(rules.size == 1 && rules.single().reference.matches(Regex("[a-z0-9][a-z0-9_-]{0,47}"))) {
                    "Managed vanilla needs exactly one target and a simple reference name"
                }
            }
            return RegenSettings(rules, number("player-radius", 2, 0..32), number("claim-radius", 2, 0..8),
                number("queue-interval-ticks", 40, 20..72000).toLong(), number("max-block-changes", 8192, 1..65536),
                number("max-biome-changes", 64, 0..4096), number("tick-budget-ms", 2, 1..10) * 1_000_000L,
                flag("allow-legacy-iris"), flag("bound-worlds-only") || managed, flag("console-only"),
                managed, flag("require-lands"), flag("require-worldguard"), required, flag("adaptive-queue"),
                if (config.contains("queue-tick-budget-ms")) number("queue-tick-budget-ms", 10, 1..10) else null,
                number("queue-prefetch", 4, 0..8))
        }
    }
}
