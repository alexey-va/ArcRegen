package ru.arc.regen

import org.bukkit.NamespacedKey
import org.bukkit.Server
import org.bukkit.World
import org.bukkit.WorldCreator
import org.bukkit.WorldType
import ru.arc.core.BoundedAsyncExecutor
import ru.arc.persistence.AtomicFileStore
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.CompletableFuture

/** Paper does not load secondary vanilla dimensions on startup. Only follow a receipt inside our own reference. */
internal class VanillaReferences(private val server: Server) {
    private val worker = BoundedAsyncExecutor("arcregen-references", capacity = 4)
    private val level = Server::class.java.methods.firstOrNull { it.name == "getLevelDirectory" && it.parameterCount == 0 }
        ?.invoke(server) as Path?
    private val container = server.worldContainer.toPath()
    private val version = server.minecraftVersion
    private val root = level?.resolve("dimensions")?.resolve("minecraft") ?: container
    private val valid = Regex("[a-z0-9][a-z0-9_-]{0,47}")
    private val owned = mutableMapOf<String, Receipt>()

    internal data class Receipt(val name: String, val target: UUID, val reference: UUID, val version: String)

    private fun store(name: String): AtomicFileStore<Receipt>? {
        require(valid.matches(name))
        val directory = root.resolve(name)
        if (!Files.isDirectory(directory, NOFOLLOW_LINKS) || Files.isSymbolicLink(root) ||
            level != null && (Files.isSymbolicLink(level) || Files.isSymbolicLink(level.resolve("dimensions")))) return null
        return AtomicFileStore(directory, Path.of(".arcregen-reference"), 512, {
            "${it.name} ${it.target} ${it.reference} ${it.version}".encodeToByteArray()
        }, { bytes ->
            val parts = bytes.decodeToString().split(' ')
            require(parts.size == 4 && parts.first() == name)
            Receipt(name, UUID.fromString(parts[1]), UUID.fromString(parts[2]), parts[3])
        })
    }

    fun remember(target: World, reference: World): CompletableFuture<Receipt> {
        val record = Receipt(reference.key.key, target.uid, reference.uid, version)
        owned[record.name] = record
        return worker.submit { checkNotNull(store(record.name)) { "Не найден каталог эталона" }.write(record) }
    }

    fun read(rules: List<WorldPolicy>): CompletableFuture<List<Receipt>> {
        val names = rules.map { it.reference.removePrefix("minecraft:") }.filter(valid::matches).distinct()
        return worker.submit { names.mapNotNull { name ->
            if (!Files.isRegularFile(root.resolve(name).resolve(".arcregen-reference"), NOFOLLOW_LINKS)) null
            else checkNotNull(store(name)).loadOrNull()
        } }
    }

    fun reopen(receipts: List<Receipt>, settings: RegenSettings, terrain: TerrainSources) {
        for (record in receipts) {
            owned[record.name] = record
            val target = server.getWorld(record.target) ?: continue
            val rule = settings.rule(target) ?: continue
            if (rule.reference.removePrefix("minecraft:") != record.name) continue
            check(record.version == version && terrain.kind(target) == "vanilla") { "Проверьте версию эталона ${record.name}" }
            val key = NamespacedKey.minecraft(record.name)
            val reference = server.getWorld(key) ?: run {
                check(server.getWorld(record.name) == null && !server.spigot().bukkitConfig.contains("worlds.${record.name}"))
                val creator = WorldCreator(record.name).environment(World.Environment.NORMAL).type(WorldType.NORMAL)
                    .seed(target.seed).generateStructures(target.canGenerateStructures())
                check(creator.key() == key)
                checkNotNull(server.createWorld(creator)) { "Не удалось загрузить эталон ${record.name}" }
            }
            check(reference.key == key && reference.uid == record.reference) { "Изменился идентификатор эталона ${record.name}" }
            terrain.validate(target, reference)
        }
    }

    fun validate(target: World, source: World) {
        require(target.key.namespace != "minecraft" || target.key.key !in owned) { "Запись в эталон запрещена" }
        if (source.key.namespace != "minecraft") return
        val record = owned[source.key.key] ?: return
        check(record.reference == source.uid && record.target == target.uid && record.version == version) {
            "Эталон создан для другого мира или версии игры"
        }
    }

    fun closeAsync() = worker.closeAsync()
}
