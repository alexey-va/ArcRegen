package ru.arc.regen

import org.bukkit.NamespacedKey
import org.bukkit.Server
import org.bukkit.World
import org.bukkit.WorldCreator
import org.bukkit.WorldType
import ru.arc.core.BoundedAsyncExecutor
import ru.arc.persistence.AtomicFileStore
import java.io.DataInputStream
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.util.Optional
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
internal class VanillaReferences(
    private val server: Server, private val managedVanilla: Boolean = false, private val level: Path? = server.paperLevel(),
) {
    private val worker = BoundedAsyncExecutor("arcregen-references", capacity = 4)
    private val container = server.worldContainer.toPath()
    private val version = server.minecraftVersion
    private val root = level?.resolve("dimensions")?.resolve("minecraft") ?: container
    private val valid = Regex("[a-z0-9][a-z0-9_-]{0,47}")
    private val owned = ConcurrentHashMap<String, Receipt>()
    private var retired: Receipt? = null

    internal data class Receipt(val name: String, val target: UUID, val reference: UUID, val version: String)

    private fun store(name: String, parent: Path = root): AtomicFileStore<Receipt>? {
        require(valid.matches(name))
        val directory = parent.resolve(name)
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

    // Called during plugin enable, before any world creation, scheduling or queue activation.
    fun select(settings: RegenSettings): RegenSettings {
        if (!managedVanilla || version != "26.3") return settings
        check(level != null) { "Не найден каталог уровня Paper 26.3" }
        val rule = settings.rules.single()
        val name = rule.reference
        val next = "${name}_26_3"
        val locations = listOf(container, root).filterNot {
            Files.notExists(it.resolve(name).resolve(".arcregen-reference"), NOFOLLOW_LINKS)
        }
        if (locations.isEmpty()) {
            check(Files.notExists(root.resolve(next).resolve(".arcregen-reference"), NOFOLLOW_LINKS)) {
                "Утеряна исходная привязка эталона $name"
            }
            return settings
        }
        val parent = checkNotNull(locations.singleOrNull()) { "Две привязки эталона $name" }
        val previous = checkNotNull(store(name, parent)?.loadOrNull()) { "Не удалось прочитать привязку эталона $name" }
        if (parent == root && previous.version == version) return settings
        check(previous.version == "1.21.11" && previous.target != previous.reference &&
            server.getWorld(previous.target)?.matchesWorld(rule.target) == true && valid.matches(next) &&
            rule.target.removePrefix("minecraft:") != next) { "Проверьте версию и привязку эталона $name" }
        val legacy = container.resolve(name)
        val migrated = root.resolve(name)
        if (Files.notExists(migrated, NOFOLLOW_LINKS)) {
            check(Files.isRegularFile(legacy.resolve("level.dat"), NOFOLLOW_LINKS)) { "Проверьте каталог эталона $name" }
            checkLegacyId(previous, legacy)
        } else {
            // Paper may import the dimension without moving plugin-owned files from the legacy folder.
            checkPaperId(previous, migrated)
            if (parent == container && !Files.notExists(legacy.resolve("uid.dat"), NOFOLLOW_LINKS)) {
                checkLegacyId(previous, legacy)
            }
        }
        retired = previous
        return settings.copy(rules = listOf(rule.copy(reference = next)))
    }

    private fun checkLegacyId(record: Receipt, directory: Path) {
        val file = directory.resolve("uid.dat")
        check(Files.isRegularFile(file, NOFOLLOW_LINKS) && Files.size(file) == 16L &&
            DataInputStream(Files.newInputStream(file, NOFOLLOW_LINKS)).use {
                UUID(it.readLong(), it.readLong()) == record.reference
            }) { "Не совпадает uid.dat эталона ${record.name}" }
    }

    // Verify a migrated, unloaded dimension without opening it: WorldCreator may otherwise
    // create new metadata. Use the server's bounded NBT parser only on the matching layout.
    private fun checkPaperId(record: Receipt, directory: Path) {
        val file = directory.resolve("data/paper/metadata.dat")
        check(Files.isDirectory(directory, NOFOLLOW_LINKS) &&
            !Files.isSymbolicLink(directory.resolve("data")) && !Files.isSymbolicLink(file.parent) &&
            Files.isRegularFile(file, NOFOLLOW_LINKS)) { "Нет метаданных эталона ${record.name}" }
        val limit = Class.forName("net.minecraft.nbt.NbtAccounter")
        val tag = Class.forName("net.minecraft.nbt.NbtIo").getMethod("readCompressed", Path::class.java, limit)
            .invoke(null, file, limit.getMethod("create", Long::class.javaPrimitiveType).invoke(null, 65536L))
        val data = tag.javaClass.getMethod("getCompoundOrEmpty", String::class.java).invoke(tag, "data")
        val id = (data.javaClass.getMethod("getIntArray", String::class.java).invoke(data, "uuid") as Optional<*>)
            .orElseThrow() as IntArray
        val bytes = ByteBuffer.allocate(16)
        check(id.size == 4) { "Некорректный UUID эталона ${record.name}" }
        bytes.asIntBuffer().put(id)
        check(UUID(bytes.long, bytes.long) == record.reference) { "Не совпадает UUID эталона ${record.name}" }
    }

    fun remember(target: World, reference: World): CompletableFuture<Receipt> {
        val record = Receipt(reference.key.key, target.uid, reference.uid, version)
        require(record.target != record.reference && record.reference != retired?.reference &&
            target.generator == null && reference.generator == null)
        reference.checkVanillaSlot(server, record.name, root.resolve(record.name))
        return worker.submit {
            val receipt = checkNotNull(store(record.name)) { "Не найден каталог эталона" }
            check(Files.notExists(receipt.path, NOFOLLOW_LINKS)) { "У эталона уже есть привязка" }
            if (level == null) checkLegacyId(record, root.resolve(record.name))
            receipt.write(record).also { owned[it.name] = it }
        }
    }

    fun read(rules: List<WorldPolicy>): CompletableFuture<List<Receipt>> {
        val names = rules.map { it.reference.removePrefix("minecraft:") }.filter(valid::matches).distinct()
        return worker.submit { names.mapNotNull { name ->
            if (Files.notExists(root.resolve(name).resolve(".arcregen-reference"), NOFOLLOW_LINKS)) null
            else checkNotNull(store(name)?.loadOrNull()) { "Не удалось прочитать привязку эталона $name" }.also {
                check(it.reference != retired?.reference) { "У эталонов совпадают идентификаторы" }
                if (level == null) checkLegacyId(it, root.resolve(name))
                else if (version == "26.3") checkPaperId(it, root.resolve(name))
            }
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
