package ru.arc.regen

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.bukkit.Location
import org.bukkit.Server
import org.bukkit.World
import org.bukkit.configuration.file.YamlConfiguration
import org.bukkit.entity.Player
import org.bukkit.event.player.PlayerPortalEvent
import org.bukkit.event.player.PlayerRespawnEvent
import com.destroystokyo.paper.event.player.PlayerSetSpawnEvent
import org.bukkit.event.player.PlayerTeleportEvent
import org.bukkit.plugin.java.JavaPlugin
import java.io.DataOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit.SECONDS
import kotlin.io.path.createTempDirectory

class VanillaReferencesTest : FunSpec({
    test("26.3 selects a separate managed reference and leaves the 1.21.11 receipt and world untouched") {
        withReference { server, _, target, reference, directory ->
            val settings = rules()
            val level = Files.createDirectory(directory.parent.resolve("level"))
            Files.createFile(directory.resolve("level.dat"))
            server.managed { refs ->
                refs.select(settings) shouldBe settings
                refs.remember(target, reference).get(5, SECONDS)
            }
            val marker = directory.resolve(".arcregen-reference")
            val original = Files.readString(marker)
            every { server.minecraftVersion } returns "26.3"
            server.managed(level) { refs ->
                val switched = refs.select(settings)
                switched.rules.single() shouldBe settings.rules.single().copy(reference = "reference_26_3")
                refs.read(switched.rules).get(5, SECONDS) shouldBe emptyList()
                shouldThrow<IllegalStateException> { refs.validate(target, reference) }
                val fresh = server.vanilla("reference_26_3")
                val key = fresh.key
                val destination = Files.createDirectories(level.resolve("dimensions/minecraft/reference_26_3"))
                every { fresh.worldPath } returns destination
                every { server.getWorld(key) } returns fresh
                every { server.getWorld("reference_26_3") } returns fresh
                refs.remember(target, fresh).get(5, SECONDS)
                refs.validate(target, fresh)
                Files.readString(destination.resolve(".arcregen-reference")) shouldBe
                    "reference_26_3 ${target.uid} ${fresh.uid} 26.3"
            }
            Files.readString(marker) shouldBe original
            server.managed(level) { refs ->
                val switched = refs.select(settings)
                // Missing Paper metadata must not let WorldCreator build a new world over the saved reference.
                shouldThrow<ExecutionException> { refs.read(switched.rules).get(5, SECONDS) }
                verify(exactly = 0) { server.createWorld(any()) }
            }
            every { server.minecraftVersion } returns "1.21.11"
            server.managed { refs ->
                refs.select(settings) shouldBe settings
                refs.read(settings.rules).get(5, SECONDS).single().reference shouldBe reference.uid
            }
        }
    }

    test("a foreign, corrupt or ambiguous legacy binding never authorizes switching slots") {
        withReference { server, _, target, reference, directory ->
            val level = Files.createDirectory(directory.parent.resolve("level"))
            val marker = directory.resolve(".arcregen-reference")
            Files.createFile(directory.resolve("level.dat"))
            server.managed { it.remember(target, reference).get(5, SECONDS) }
            val original = Files.readString(marker)
            every { server.minecraftVersion } returns "26.3"
            server.managed(level) { refs ->
                val wrong = UUID.randomUUID()
                every { server.getWorld(wrong) } returns null
                for (value in listOf(original.replace(target.uid.toString(), wrong.toString()),
                    original.replace(reference.uid.toString(), wrong.toString()),
                    original.replace("1.21.11", "26.2"))) {
                    Files.writeString(marker, value)
                    shouldThrow<IllegalStateException> { refs.select(rules()) }
                    Files.readString(marker) shouldBe value
                }
                Files.writeString(marker, "truncated")
                shouldThrow<IllegalArgumentException> { refs.select(rules()) }
                Files.writeString(marker, original)
                val duplicate = Files.createDirectories(level.resolve("dimensions/minecraft/reference"))
                Files.writeString(duplicate.resolve(".arcregen-reference"), original)
                shouldThrow<IllegalStateException> { refs.select(rules()) }
                verify(exactly = 0) { server.createWorld(any()) }
            }
        }
    }

    test("a preloaded world cannot become a managed reference without a verified receipt") {
        withReference { server, terrain, target, reference, _ ->
            val settings = rules()
            server.managed { refs ->
                refs.reopen(refs.read(settings.rules).get(5, SECONDS), settings, terrain)
                shouldThrow<IllegalStateException> { refs.validate(target, reference) }
                refs.remember(target, reference).get(5, SECONDS)
                refs.validate(target, reference)
                shouldThrow<IllegalArgumentException> { refs.validate(reference, target) }
                shouldThrow<ExecutionException> { refs.remember(target, reference).get(5, SECONDS) }
            }
            server.managed { refs ->
                val saved = refs.read(settings.rules).get(5, SECONDS)
                refs.reopen(saved, settings, terrain)
                refs.validate(target, reference)
                every { reference.uid } returns UUID.randomUUID()
                shouldThrow<IllegalStateException> { refs.validate(target, reference) }
                verify(exactly = 0) { server.createWorld(any()) }
            }
        }
    }

    test("on 1.21 a replaced uid.dat or a missing level.dat cannot silently create a new world") {
        withReference { server, terrain, target, reference, directory ->
            val settings = rules()
            server.managed { it.remember(target, reference).get(5, SECONDS) }
            server.managed { refs ->
                val receipt = refs.read(settings.rules).get(5, SECONDS)
                val key = reference.key
                every { server.getWorld(key) } returns null
                every { server.getWorld("reference") } returns null
                shouldThrow<IllegalStateException> { refs.reopen(receipt, settings, terrain) }
                Files.write(directory.resolve("uid.dat"), ByteArray(16))
                shouldThrow<ExecutionException> { refs.read(settings.rules).get(5, SECONDS) }
                shouldThrow<IllegalStateException> { refs.validate(target, reference) }
                verify(exactly = 0) { server.createWorld(any()) }
            }
        }
    }

    test("a saved reference opens from its own slot and keeps its original UUID") {
        withReference { server, terrain, target, reference, directory ->
            val settings = rules()
            server.managed { it.remember(target, reference).get(5, SECONDS) }
            Files.createFile(directory.resolve("level.dat"))
            server.managed { refs ->
                val key = reference.key
                var open = false
                every { server.getWorld(key) } answers { if (open) reference else null }
                every { server.getWorld("reference") } answers { if (open) reference else null }
                every { server.createWorld(any()) } answers {
                    open = true
                    reference
                }
                refs.reopen(refs.read(settings.rules).get(5, SECONDS), settings, terrain)
                refs.validate(target, reference)
                val expectedSeed = target.seed
                verify(exactly = 1) { server.createWorld(match { it.key() == key && it.seed() == expectedSeed }) }
            }
        }
    }

    test("configured references deny portal, teleport and saved spawn and redirect login and respawn") {
        withTerrain { server, _ ->
            val target = server.vanilla("vanilla")
            val reference = server.vanilla("reference")
            val plugin = mockk<JavaPlugin>()
            val player = mockk<Player>()
            every { plugin.server } returns server
            every { server.worlds } returns mutableListOf(target, reference)
            val safe = Location(target, 1.0, 80.0, 1.0)
            val restricted = Location(reference, 4.0, 70.0, 4.0)
            every { target.spawnLocation } returns safe
            for (name in listOf("reference", "minecraft:reference")) {
                val access = ReferenceAccess(plugin, rules(name))
                PlayerPortalEvent(player, safe, restricted).also(access::portal).isCancelled shouldBe true
                PlayerTeleportEvent(player, safe, restricted).also(access::teleport).isCancelled shouldBe true
                PlayerTeleportEvent(player, restricted, safe).also(access::teleport).isCancelled shouldBe false
                PlayerSetSpawnEvent(player, PlayerSetSpawnEvent.Cause.PLUGIN, restricted, false, false, null)
                    .also(access::setSpawn).isCancelled shouldBe true
                access.destination(restricted)?.world shouldBe target
                access.destination(safe) shouldBe null
                PlayerRespawnEvent(player, restricted, false).also(access::respawn).respawnLocation.world shouldBe target
            }
        }
    }
})

private fun rules(reference: String = "reference") = RegenSettings.read(YamlConfiguration().apply {
    set("managed-vanilla", !reference.contains(':'))
    set("worlds", listOf(mapOf("target" to "vanilla", "reference" to reference)))
})

private fun Server.managed(level: Path? = null, run: (VanillaReferences) -> Unit) {
    val refs = VanillaReferences(this, managedVanilla = true, level)
    try {
        run(refs)
    } finally {
        refs.closeAsync().get(5, SECONDS)
    }
}

private fun withReference(run: (Server, TerrainSources, World, World, Path) -> Unit) {
    withTerrain { server, terrain ->
        val target = server.vanilla("vanilla")
        val reference = server.vanilla("reference")
        val root = createTempDirectory("arcregen-reference-")
        try {
            val directory = Files.createDirectory(root.resolve("reference"))
            DataOutputStream(Files.newOutputStream(directory.resolve("uid.dat"))).use {
                it.writeLong(reference.uid.mostSignificantBits)
                it.writeLong(reference.uid.leastSignificantBits)
            }
            val key = reference.key
            every { server.worldContainer } returns root.toFile()
            every { server.minecraftVersion } returns "1.21.11"
            every { server.getWorld("reference") } returns reference
            every { server.getWorld(key) } returns reference
            every { reference.worldPath } returns directory
            run(server, terrain, target, reference, directory)
        } finally {
            root.toFile().deleteRecursively()
        }
    }
}
