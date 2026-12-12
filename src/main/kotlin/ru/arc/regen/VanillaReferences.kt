package ru.arc.regen

import org.bukkit.NamespacedKey
import org.bukkit.Server
import org.bukkit.World
import org.bukkit.WorldCreator
import org.bukkit.WorldType
import ru.arc.core.BoundedAsyncExecutor
import ru.arc.persistence.AtomicFileStore
import java.io.DataInputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap

internal fun Server.paperLevel(): Path? =
    Server::class.java.methods.firstOrNull { it.name == "getLevelDirectory" && it.parameterCount == 0 }
        ?.invoke(this) as Path?

internal fun World.checkVanillaSlot(server: Server, expected: String, directory: Path) {
    check(name == expected && key == NamespacedKey.minecraft(expected) &&
        worldPath.toAbsolutePath().normalize() == directory.toAbsolutePath().normalize() &&
        server.getWorld(key) === this && server.getWorld(expected) === this && server.getWorld(uid) === this) {
        "Не совпадают имя, ключ или каталог эталона $expected"
    }
}

/** Paper does not load secondary vanilla dimensions on startup. Only follow a receipt inside our own reference. */
internal class VanillaReferences(private val server: Server, private val managedVanilla: Boolean = false) {
    private val worker = BoundedAsyncExecutor("arcregen-references", capacity = 4)
    private val level = server.paperLevel()
    private val container = server.worldContainer.toPath()
    private val version = server.minecraftVersion
    private val root = level?.resolve("dimensions")?.resolve("minecraft") ?: container
    private val valid = Regex("[a-z0-9][a-z0-9_-]{0,47}")
    private val owned = ConcurrentHashMap<String, Receipt>()

    internal data class Receipt(val name: String, val target: UUID, val reference: UUID, val version: String)

    private fun store(name: String): AtomicFileStore<Receipt>? {
        require(valid.matches(name))
        val directory = root.resolve(name)
        if (!Files.isDirectory(directory, NOFOLLOW_LINKS) || Files.isSymbolicLink(container) || Files.isSymbolicLink(root) ||
            level != null && (Files.isSymbolicLink(level) || Files.isSymbolicLink(level.resolve("dimensions")))) return null
        return AtomicFileStore(directory, Path.of(".arcregen-reference"), 512, {
            "${it.name} ${it.target} ${it.reference} ${it.version}".encodeToByteArray()
        }, { bytes ->
            val parts = bytes.decodeToString().split(' ')
            require(parts.size == 4 && parts.first() == name)
            Receipt(name, UUID.fromString(parts[1]), UUID.fromString(parts[2]), parts[3])
        })
    }

    // Paper 1.21 persists this pair of longs eagerly. Paper 26 stores the UUID in dimension metadata.
    private fun checkWorldId(record: Receipt) {
        if (level != null) return
        val file = root.resolve(record.name).resolve("uid.dat")
        check(Files.isRegularFile(file, NOFOLLOW_LINKS) && Files.size(file) == 16L &&
            DataInputStream(Files.newInputStream(file, NOFOLLOW_LINKS)).use {
                UUID(it.readLong(), it.readLong()) == record.reference
            }) { "Не совпадает uid.dat эталона ${record.name}" }
    }

    fun remember(target: World, reference: World): CompletableFuture<Receipt> {
        val record = Receipt(reference.key.key, target.uid, reference.uid, version)
        require(record.target != record.reference && target.generator == null && reference.generator == null)
        reference.checkVanillaSlot(server, record.name, root.resolve(record.name))
        return worker.submit {
            val receipt = checkNotNull(store(record.name)) { "Не найден каталог эталона" }
            check(Files.notExists(receipt.path, NOFOLLOW_LINKS)) { "У эталона уже есть привязка" }
            checkWorldId(record)
            receipt.write(record).also { owned[it.name] = it }
        }
    }

    fun read(rules: List<WorldPolicy>): CompletableFuture<List<Receipt>> {
        val names = rules.map { it.reference.removePrefix("minecraft:") }.filter(valid::matches).distinct()
        return worker.submit { names.mapNotNull { name ->
            if (Files.notExists(root.resolve(name).resolve(".arcregen-reference"), NOFOLLOW_LINKS)) null
            else checkNotNull(store(name)?.loadOrNull()) { "Не удалось прочитать привязку эталона $name" }.also(::checkWorldId)
        } }
    }

    fun reopen(receipts: List<Receipt>, settings: RegenSettings, terrain: TerrainSources) {
        for (record in receipts) {
            val target = server.getWorld(record.target) ?: continue
            val rule = settings.rule(target) ?: continue
            if (rule.reference.removePrefix("minecraft:") != record.name) continue
            check(valid.matches(record.name) && record.target != record.reference && record.version == version &&
                terrain.kind(target) == "vanilla") { "Проверьте версию и привязку эталона ${record.name}" }
            val key = NamespacedKey.minecraft(record.name)
            val directory = root.resolve(record.name)
            val reference = server.getWorld(key) ?: run {
                // WorldCreator otherwise silently creates a new world when the old directory vanished.
                val metadata = if (level == null) "level.dat" else "data/paper/metadata.dat"
                check(Files.isDirectory(directory, NOFOLLOW_LINKS) && Files.isRegularFile(directory.resolve(metadata), NOFOLLOW_LINKS) &&
                    Files.isRegularFile(directory.resolve(".arcregen-reference"), NOFOLLOW_LINKS)) {
                    "Нет сохранённого мира-эталона ${record.name}"
                }
                check(server.getWorld(record.name) == null && !server.spigot().bukkitConfig.contains("worlds.${record.name}"))
                val creator = WorldCreator(record.name).environment(World.Environment.NORMAL).type(WorldType.NORMAL)
                    .seed(target.seed).generateStructures(target.canGenerateStructures())
                check(creator.key() == key)
                checkNotNull(server.createWorld(creator)) { "Не удалось загрузить эталон ${record.name}" }
            }
            reference.checkVanillaSlot(server, record.name, directory)
            check(reference.uid == record.reference) { "Изменился идентификатор эталона ${record.name}" }
            terrain.validate(target, reference)
            owned[record.name] = record
        }
    }

    fun validate(target: World, source: World) {
        require(target.key.namespace != "minecraft" || !owned.containsKey(target.key.key)) { "Запись в эталон запрещена" }
        val record = if (source.key.namespace == "minecraft") owned[source.key.key] else null
        if (record == null) {
            check(!managedVanilla) { "Нет подтверждённой привязки эталона ArcRegen" }
            return
        }
        check(record.reference == source.uid && record.target == target.uid && record.version == version) {
            "Эталон создан для другого мира или версии игры"
        }
        source.checkVanillaSlot(server, record.name, root.resolve(record.name))
    }

    fun closeAsync() = worker.closeAsync()
}
