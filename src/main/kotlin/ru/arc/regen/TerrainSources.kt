package ru.arc.regen

import org.bukkit.NamespacedKey
import org.bukkit.World
import org.bukkit.WorldCreator
import org.bukkit.WorldType
import org.bukkit.plugin.java.JavaPlugin
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.util.Optional
import java.util.concurrent.CompletableFuture

/** Only prepare may inspect paths or request a new world. A loaded reference is always explicit. */
internal class TerrainSources(
    private val plugin: JavaPlugin,
    private val allowLegacyIris: Boolean = false,
    private val ordinary: (World) -> Boolean = ::usesNormalOverworld,
) {
    private val server get() = plugin.server
    private val safeName = Regex("[a-z0-9][a-z0-9_-]{0,47}")

    fun kind(world: World): String = if (inspect(world) == null) "vanilla" else "iris"

    fun validate(target: World, reference: World) {
        check(server.isPrimaryThread) { "Проверка миров доступна только на потоке сервера" }
        require(target.uid != reference.uid && target.key != reference.key && !target.name.equals(reference.name, true)) {
            "Эталон должен быть отдельным миром"
        }
        check(reference.players.isEmpty()) { "В эталоне есть игроки" }
        require(target.seed == reference.seed && target.minHeight == reference.minHeight &&
            target.maxHeight == reference.maxHeight && target.canGenerateStructures() == reference.canGenerateStructures()) {
            "У миров отличаются сид, высота или генерация структур"
        }
        val source = inspect(target)
        val donor = inspect(reference, isReference = true)
        require((source == null) == (donor == null)) { "Разные типы генераторов" }
        if (source != null && donor != null) {
            require(target.generator !== reference.generator && source.engine !== donor.engine) {
                "У миров общий генератор или движок Iris"
            }
            require(source.signature == donor.signature) { "Не совпадают измерение, набор или эпоха Iris" }
        }
    }

    fun prepare(target: World, name: String): String {
        require(safeName.matches(name) && name !in setOf("iris", "benchmark", "overworld", "the_nether", "the_end")) {
            "Недопустимое имя эталона"
        }
        val source = inspect(target)
        val key = if (source == null) NamespacedKey.minecraft(name) else checkNotNull(NamespacedKey.fromString("iris:$name"))
        val directory = checkFree(name, key)
        if (source != null) {
            val dimension = source.signature.dimension
            require(!source.signature.legacy) { "Для Iris 3.9.2 укажите уже созданный эталон" }
            require(safeName.matches(dimension) && dimension != "default") { "Недопустимое измерение Iris" }
            check(server.dispatchCommand(server.consoleSender, "iris:iris create $name type=$dimension seed=${target.seed}")) {
                "Iris не принял команду создания мира"
            }
            return "Запрос на создание $key передан Iris. Дождитесь загрузки и проверьте пару миров."
        }
        val creator = WorldCreator(name).environment(World.Environment.NORMAL).type(WorldType.NORMAL)
            .seed(target.seed).generateStructures(target.canGenerateStructures())
        require(creator.key() == key) { "Имя зарезервировано сервером" }
        val created = checkNotNull(server.createWorld(creator)) { "Сервер не создал эталон" }
        created.checkVanillaSlot(server, name, directory)
        validate(target, created)
        return "Эталон ${created.name} создан и проверен."
    }

    private fun checkFree(name: String, key: NamespacedKey): Path {
        // Paper 26 stores dimensions under the main level. Paper 1.21 still uses worldContainer/name.
        val level = server.paperLevel()
        val names = mutableSetOf(name)
        if (level != null) {
            val prefix = "${level.fileName}_iris_"
            require(!name.startsWith(prefix, true) && !name.equals("${level.fileName}_nether", true) &&
                !name.equals("${level.fileName}_the_end", true)) { "Укажите свободное короткое имя эталона" }
            if (key.namespace == "iris") names.addAll(listOf(prefix + name, "iris_$name"))
            val dimensions = level.resolve("dimensions")
            val parent = dimensions.resolve(key.namespace)
            require(!Files.isSymbolicLink(level) && !Files.isSymbolicLink(dimensions) && !Files.isSymbolicLink(parent) &&
                Files.notExists(parent.resolve(name), NOFOLLOW_LINKS)) { "Путь измерения занят или недоступен" }
        }
        val container = server.worldContainer.toPath()
        require(!Files.isSymbolicLink(container) && server.getWorld(key) == null && names.all {
            server.getWorld(it) == null && Files.notExists(container.resolve(it), NOFOLLOW_LINKS) &&
                !server.spigot().bukkitConfig.contains("worlds.$it")
        }) { "Имя, настройки или каталог эталона уже заняты" }
        return (level?.resolve("dimensions")?.resolve(key.namespace) ?: container).resolve(name)
    }

    private class IrisSource(val engine: Any, val signature: Signature)
    internal data class Signature(val dimension: String, val pack: String, val epoch: String, val legacy: Boolean = false)

    // This build records new chunk coordinates without touching the region. BetterStructures
    // may place structures later, so its observer is never safe on a pristine reference.
    private fun isGenerationWitness(type: Class<*>): Boolean {
        if (type.name != "com.magmaguy.betterstructures.listeners.ExternalGeneration\$GenerationWitness") return false
        val owner = server.pluginManager.getPlugin("BetterStructures") ?: return false
        return owner.isEnabled && owner.pluginMeta.version == "2.7.17-local.3" &&
            type.classLoader === owner.javaClass.classLoader
    }

    private fun inspect(world: World, isReference: Boolean = false): IrisSource? {
        check(server.isPrimaryThread && server.getWorld(world.uid) === world) { "Нужен загруженный мир на потоке сервера" }
        // Paper 26 reopens Iris dimensions as CUSTOM, even when newly created as NORMAL.
        val generator = world.generator
        require(world.environment == World.Environment.NORMAL ||
            (generator != null && world.environment == World.Environment.CUSTOM && world.key.namespace == "iris")) {
            "Поддерживаются обычные миры и измерения Iris"
        }
        if (generator == null) {
            // A disabled generator can leave a null Bukkit generator in an explicitly configured world.
            val settings = server.spigot().bukkitConfig.getConfigurationSection("worlds.${world.name}")
            for (populator in world.populators) {
                require(!isReference && isGenerationWitness(populator.javaClass)) {
                    "Мир ${world.name} — неподдерживаемый обработчик генерации ${populator.javaClass.name.substringAfterLast('.')}"
                }
            }
            require(world.key.namespace == "minecraft" && world.biomeProvider == null &&
                world.worldType == WorldType.NORMAL && ordinary(world) && settings?.getString("generator").isNullOrBlank() &&
                settings?.getString("biome-provider").isNullOrBlank() &&
                (world.key.key != "overworld" || server.worldType.lowercase() in setOf("default", "normal", "minecraft:normal"))) {
                "Не удалось подтвердить обычную ванильную генерацию"
            }
            return null
        }
        val iris = checkNotNull(server.pluginManager.getPlugin("Iris")?.takeIf { it.isEnabled }) {
            "Неизвестный генератор или Iris отключён"
        }
        val loader = iris.javaClass.classLoader
        val version = iris.pluginMeta.version
        val legacy = version == "3.9.2-1.20.1-1.21.11"
        require(!legacy || allowLegacyIris) { "У Iris 3.9.2 нет истории эпох. Проверка по CRC32 отключена" }
        require(legacy || version == "4.3.8") { "Неподдерживаемая версия Iris $version" }
        val type = if (legacy) "com.volmit.iris.engine.platform" else "art.arcane.iris.platform.generation"
        try {
            require(generator.javaClass === loader.loadClass("$type.BukkitChunkGenerator")) { "Неизвестный генератор мира" }
            val engine = generator.read("getEngine")
            check(generator.read("isStudio") == false && engine.read("isClosed") == false && engine.read("hasFailed") == false) {
                "Iris Studio или движок недоступен"
            }
            val dimension = generator.read("getDimensionKey") as String
            require(dimension.isNotBlank()) { "У Iris нет измерения" }
            if (legacy) {
                val bound = engine.read("getWorld")
                val pack = engine.read("getDimension")
                check(bound.read("realWorld") === world && bound.read("getRawWorldSeed") == world.seed &&
                    bound.read("minHeight") == world.minHeight && bound.read("maxHeight") == world.maxHeight &&
                    pack.read("getLoadKey") == dimension) { "Неверная привязка движка Iris 3.9.2" }
                val hash = engine.read("getHash32") as CompletableFuture<*>
                check(hash.isDone && !hash.isCompletedExceptionally) { "Нет контрольной суммы Iris 3.9.2" }
                val crc = checkNotNull(hash.getNow(null) as? Long) { "Нет CRC32 набора Iris" }
                check(crc in 1..0xffffffffL) { "Пустая контрольная сумма Iris" }
                val revision = pack.read("getVersion") as Int
                return IrisSource(engine, Signature(dimension, crc.toString(), revision.toString(), true))
            }
            val api = loader.loadClass("art.arcane.iris.api.terrain.IrisTerrainService")
            val registration = server.servicesManager.getRegistrations(api).singleOrNull()
            check(registration != null && registration.plugin === iris) { "Нет единственного сервиса рельефа Iris" }
            val result = api.getMethod("worldInfo", World::class.java).invoke(registration.provider, world) as Optional<*>
            val info = checkNotNull(result.orElse(null)) { "Мир ещё не готов в Iris" }
            check(info.read("worldIdentity") == world.key.toString() && info.read("dimensionKey") == dimension &&
                info.read("studio") == false && info.read("seed") == world.seed &&
                info.read("minHeight") == world.minHeight && info.read("maxHeight") == world.maxHeight) {
                "Неверная привязка мира Iris"
            }
            val manifest = generator.read("getGenerationHistory").read("manifest")
            return IrisSource(engine, irisEpoch(world, dimension, manifest))
        } catch (e: ReflectiveOperationException) {
            throw IllegalStateException("Не удалось проверить API Iris $version", e)
        } catch (e: ClassCastException) {
            throw IllegalStateException("Неверный формат данных Iris $version", e)
        } catch (e: LinkageError) {
            throw IllegalStateException("Несовместимый API Iris $version", e)
        }
    }

    internal fun irisEpoch(world: World, dimension: String, manifest: Any): Signature {
        // A matching active epoch alone says nothing about chunks generated before a pack update.
        check((manifest.read("epochs") as Collection<*>).size == 1 &&
            (manifest.read("activations") as Collection<*>).size == 1) { "У мира несколько эпох генерации Iris" }
        val epoch = manifest.read("activeEpoch")
        val contract = epoch.read("dimensionContract")
        check(epoch.read("worldSeed") == world.seed && contract.read("dimensionKey") == dimension &&
            contract.read("minHeight") == world.minHeight && contract.read("maxHeight") == world.maxHeight) {
            "Эпоха Iris не соответствует миру"
        }
        return Signature(dimension, epoch.read("packFingerprint") as String, epoch.read("epochId") as String)
    }

    private fun Any.read(method: String) = checkNotNull(javaClass.getMethod(method).invoke(this)) {
        "Iris не предоставил данные $method"
    }
}

// CraftWorld reports NORMAL for both AMPLIFIED and LARGE_BIOMES. Verify both registry keys
// on Mojang-mapped Paper. Unknown providers and unsupported server versions fail closed.
private fun usesNormalOverworld(world: World): Boolean = protectionRead(false) {
    fun Any.call(name: String) = javaClass.getMethod(name).invoke(this)
    fun Any.overworld(settings: String): Boolean {
        val key = Class.forName(settings).getField("OVERWORLD").get(null)
        return javaClass.getMethod("stable", key.javaClass).invoke(this, key) == true
    }
    val handle = world.call("getHandle")
    val generator = handle.call("getChunkSource").call("getGenerator")
    if (generator.javaClass.name != "net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator" ||
        !generator.call("getBiomeSource").overworld("net.minecraft.world.level.biome.MultiNoiseBiomeSourceParameterLists")
    ) return@protectionRead false

    val settings = "net.minecraft.world.level.levelgen.NoiseGeneratorSettings"
    if (generator.overworld(settings)) return@protectionRead true

    // OreControl can replace the keyed holder with a direct copy at WorldInitEvent.
    // Compare the entire record with the world's registry, including the ore-vein flag.
    val holder = generator.call("generatorSettings")
    val key = Class.forName(settings).getField("OVERWORLD").get(null)
    val registered = Class.forName("net.minecraft.core.HolderGetter\$Provider")
        .getMethod("getOrThrow", key.javaClass).invoke(handle.call("registryAccess"), key)
    matchesInlineSettings(holder.call("unwrapKey") as Optional<*>, holder.call("value"), registered.call("value"))
}

internal fun matchesInlineSettings(key: Optional<*>, actual: Any, registered: Any): Boolean =
    key.isEmpty && actual.javaClass === registered.javaClass && actual == registered
