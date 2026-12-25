package ru.arc.regen

import com.magmaguy.betterstructures.listeners.ExternalGeneration.GenerationWitness
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import org.bukkit.NamespacedKey
import org.bukkit.Server
import org.bukkit.World
import org.bukkit.WorldCreator
import org.bukkit.WorldType
import org.bukkit.configuration.file.YamlConfiguration
import org.bukkit.generator.BlockPopulator
import org.bukkit.generator.ChunkGenerator
import org.bukkit.plugin.Plugin
import org.bukkit.plugin.java.JavaPlugin
import ru.arc.paper.testing.MockBukkitTestRuntime
import java.util.Optional
import java.util.UUID
import kotlin.io.path.createTempDirectory

class TerrainSourcesTest : FunSpec({
    test("an inline noise preset must match every setting and cannot disguise a different registry key") {
        data class Settings(val terrain: String, val oreVeins: Boolean)
        val vanilla = Settings("overworld", true)
        val direct = Optional.empty<String>()
        matchesInlineSettings(direct, vanilla.copy(), vanilla) shouldBe true
        matchesInlineSettings(direct, vanilla.copy(oreVeins = false), vanilla) shouldBe false
        matchesInlineSettings(direct, vanilla.copy(terrain = "amplified"), vanilla) shouldBe false
        matchesInlineSettings(Optional.of("custom"), vanilla.copy(), vanilla) shouldBe false
    }

    test("only independent, loaded vanilla worlds with matching generation settings can pair") {
        withTerrain { server, terrain ->
            val target = server.vanilla("world")
            val reference = server.vanilla("reference")
            terrain.kind(target) shouldBe "vanilla"
            terrain.validate(target, reference)
            every { reference.players } returns mutableListOf(mockk())
            shouldThrow<IllegalStateException> { terrain.validate(target, reference) }
            every { reference.players } returns mutableListOf()
            val populator = mockk<BlockPopulator>()
            every { target.populators } returns mutableListOf(populator)
            shouldThrow<IllegalArgumentException> { terrain.kind(target) }
            every { target.populators } returns mutableListOf()
            val host = mockk<JavaPlugin>()
            every { host.server } returns server
            val amplified = TerrainSources(host, ordinary = { it !== reference })
            shouldThrow<IllegalArgumentException> { amplified.validate(target, reference) }
            shouldThrow<IllegalArgumentException> { terrain.validate(target, target) }
            every { reference.seed } returns 12L
            shouldThrow<IllegalArgumentException> { terrain.validate(target, reference) }
            every { reference.seed } returns 11L
            every { reference.minHeight } returns 0
            shouldThrow<IllegalArgumentException> { terrain.validate(target, reference) }
            every { reference.minHeight } returns -64
            every { reference.canGenerateStructures() } returns false
            shouldThrow<IllegalArgumentException> { terrain.validate(target, reference) }
            every { reference.canGenerateStructures() } returns true
            every { reference.worldType } returns WorldType.FLAT
            shouldThrow<IllegalArgumentException> { terrain.validate(target, reference) }
            every { reference.worldType } returns WorldType.NORMAL
            val id = reference.uid
            every { server.getWorld(id) } returns null
            shouldThrow<IllegalStateException> { terrain.validate(target, reference) }
            verify(exactly = 0) { server.createWorld(any()) }
        }
    }

    test("only the verified BetterStructures observer is safe on the restore target, never on the reference") {
        withTerrain { server, terrain ->
            val target = server.vanilla("vanilla")
            val reference = server.vanilla("arc_regen_vanilla")
            val structures = mockk<JavaPlugin>()
            every { server.pluginManager.getPlugin("BetterStructures") } returns structures
            every { structures.isEnabled } returns true
            every { structures.pluginMeta.version } returns "2.7.17-local.3"
            val witness = GenerationWitness(target)
            every { target.populators } returns mutableListOf(witness)
            terrain.kind(target) shouldBe "vanilla"
            terrain.validate(target, reference)

            every { reference.populators } returns mutableListOf(GenerationWitness(reference))
            shouldThrow<IllegalArgumentException> { terrain.validate(target, reference) }
                .message shouldBe "Мир arc_regen_vanilla — неподдерживаемый обработчик генерации ExternalGeneration\$GenerationWitness"
            every { reference.populators } returns mutableListOf()
            every { target.populators } returns mutableListOf(witness, mockk<BlockPopulator>())
            shouldThrow<IllegalArgumentException> { terrain.validate(target, reference) }
            every { target.populators } returns mutableListOf(witness)
            every { structures.pluginMeta.version } returns "untested"
            shouldThrow<IllegalArgumentException> { terrain.kind(target) }
            every { structures.pluginMeta.version } returns "2.7.17-local.3"
            every { structures.isEnabled } returns false
            shouldThrow<IllegalArgumentException> { terrain.kind(target) }
            every { server.pluginManager.getPlugin("BetterStructures") } returns null
            shouldThrow<IllegalArgumentException> { terrain.kind(target) }
        }
    }

    test("never falls back to vanilla when an Iris world is unbound or the generator is unknown") {
        withTerrain { server, terrain ->
            val world = server.vanilla("reference")
            server.spigot().bukkitConfig.set("worlds.reference.generator", "Iris:overworld")
            shouldThrow<IllegalArgumentException> { terrain.kind(world) }
            server.spigot().bukkitConfig.set("worlds.reference.generator", null)
            every { world.key } returns NamespacedKey.fromString("iris:reference")!!
            shouldThrow<IllegalArgumentException> { terrain.kind(world) }
            every { world.environment } returns World.Environment.CUSTOM
            shouldThrow<IllegalArgumentException> { terrain.kind(world) }
            every { world.generator } returns object : ChunkGenerator() {}
            every { server.pluginManager.getPlugin("Iris") } returns null
            shouldThrow<IllegalStateException> { terrain.kind(world) }
            val iris = mockk<Plugin>()
            every { server.pluginManager.getPlugin("Iris") } returns iris
            every { iris.isEnabled } returns true
            every { iris.pluginMeta.version } returns "3.9.2-1.20.1-1.21.11"
            shouldThrow<IllegalArgumentException> { terrain.kind(world) }.message.orEmpty().contains("CRC32") shouldBe true
        }
    }

    test("Iris uses the pack and epoch identities and rejects ambiguous or mismatched history") {
        withTerrain { server, terrain ->
            val world = server.vanilla("reference")
            fun read(manifest: TestManifest) = terrain.irisEpoch(world, "overworld", manifest)
            val baseline = read(TestManifest())
            read(TestManifest()) shouldBe baseline
            (read(TestManifest(pack = "other")) == baseline) shouldBe false
            (read(TestManifest(epoch = "other")) == baseline) shouldBe false
            shouldThrow<IllegalStateException> { read(TestManifest(seed = 99L)) }
            shouldThrow<IllegalStateException> { read(TestManifest(epochs = 2)) }
            shouldThrow<IllegalStateException> { read(TestManifest(activations = 2)) }
        }
    }

    test("prepare rejects reserved names, paths and command arguments before accessing the server") {
        val terrain = TerrainSources(mockk())
        val world = mockk<World>()
        for (name in listOf("", "iris", "the_nether", "../maps", "dir/world", "iris:ref", "ref seed=42", "ref\nstop", "a".repeat(49))) {
            shouldThrow<IllegalArgumentException> { terrain.prepare(world, name) }
        }
    }

    test("prepare refuses existing storage, then creates only a fresh vanilla world using the original seed") {
        withTerrain { server, terrain ->
            val target = server.vanilla("world")
            val reference = server.vanilla("reference")
            val root = createTempDirectory("arcregen-worlds-").toFile()
            try {
                val occupied = root.resolve("reference")
                occupied.mkdir() shouldBe true
                every { server.worldContainer } returns root
                val level = root.resolve("world").toPath()
                val dimension = level.resolve("dimensions/minecraft/reference")
                val levelDirectory = Server::class.java.methods.singleOrNull { it.name == "getLevelDirectory" && it.parameterCount == 0 }
                if (levelDirectory != null) every { levelDirectory.invoke(server) } returns level
                every { reference.worldPath } returns if (levelDirectory != null) dimension else occupied.toPath()
                var created = false
                every { server.getWorld(NamespacedKey.minecraft("reference")) } answers { if (created) reference else null }
                every { server.getWorld("reference") } answers { if (created) reference else null }
                shouldThrow<IllegalArgumentException> { terrain.prepare(target, "reference") }
                verify(exactly = 0) { server.createWorld(any()) }
                occupied.delete() shouldBe true
                if (levelDirectory != null) {
                    dimension.toFile().mkdirs() shouldBe true
                    shouldThrow<IllegalArgumentException> { terrain.prepare(target, "reference") }
                    verify(exactly = 0) { server.createWorld(any()) }
                    dimension.toFile().delete() shouldBe true
                }
                val creator = slot<WorldCreator>()
                every { server.createWorld(capture(creator)) } answers {
                    created = true
                    reference
                }
                terrain.prepare(target, "reference")
                creator.captured.seed() shouldBe target.seed
                creator.captured.type() shouldBe WorldType.NORMAL
                creator.captured.generator() shouldBe null
                creator.captured.biomeProvider() shouldBe null
            } finally {
                root.deleteRecursively()
            }
        }
    }
})

internal fun withTerrain(run: (Server, TerrainSources) -> Unit) {
    MockBukkitTestRuntime.open().use {
        val server = mockk<Server>()
        val plugin = mockk<JavaPlugin>()
        every { plugin.server } returns server
        every { server.isPrimaryThread } returns true
        every { server.spigot().bukkitConfig } returns YamlConfiguration()
        run(server, TerrainSources(plugin, ordinary = { true }))
    }
}

internal fun Server.vanilla(name: String): World {
    val world = mockk<World>()
    val id = UUID.randomUUID()
    every { world.uid } returns id
    every { world.name } returns name
    every { world.key } returns NamespacedKey.minecraft(name)
    every { world.seed } returns 11L
    every { world.minHeight } returns -64
    every { world.maxHeight } returns 320
    every { world.canGenerateStructures() } returns true
    every { world.generator } returns null
    every { world.players } returns mutableListOf()
    every { world.biomeProvider } returns null
    every { world.populators } returns mutableListOf()
    every { world.environment } returns World.Environment.NORMAL
    every { world.worldType } returns WorldType.NORMAL
    every { getWorld(id) } returns world
    return world
}

private class TestManifest(
    private val seed: Long = 11L,
    private val pack: String = "pack",
    private val epoch: String = "epoch",
    private val epochs: Int = 1,
    private val activations: Int = 1,
) {
    fun epochs() = List(epochs) { this }
    fun activations() = List(activations) { it }
    fun activeEpoch() = this
    fun worldSeed() = seed
    fun packFingerprint() = pack
    fun epochId() = epoch
    fun dimensionContract() = this
    fun dimensionKey() = "overworld"
    fun minHeight() = -64
    fun maxHeight() = 320
}
