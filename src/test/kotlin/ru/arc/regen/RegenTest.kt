package ru.arc.regen

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import org.bukkit.ChunkSnapshot
import org.bukkit.Material
import org.bukkit.block.Biome
import org.bukkit.configuration.file.YamlConfiguration
import ru.arc.paper.testing.MockBukkitTestRuntime
import java.lang.reflect.Proxy
import java.util.UUID
import java.util.concurrent.TimeUnit

class RegenTest : FunSpec({
    fun config(yaml: String = "worlds: []") = RegenSettings.read(YamlConfiguration().apply { loadFromString(yaml) })

    test("automatic regeneration requires an explicit timer and reference") {
        config().rules shouldBe emptyList()
        val rule = config("worlds: [{target: w, reference: r, inactivity-hours: 1}]").rules.single()
        rule.inactivity shouldBe 3600000L
        due(20, rule.inactivity, 3600019) shouldBe false
        due(20, rule.inactivity, 3600020) shouldBe true
        due(20, rule.unclaim, 3600020) shouldBe false
        due(null, 1, Long.MAX_VALUE) shouldBe false
        due(40, 10, 30) shouldBe false
        for (invalid in listOf(
            "worlds: [{target: w, reference: w}]",
            "worlds: [{target: w, reference: r}, {target: r, reference: s}]",
            "worlds: [{target: w, reference: r}, {target: w, reference: s}]",
            "worlds: [{target: w, reference: r, inactivity-hours: -1}]",
            "worlds: []\nclaim-radius: -1",
            "worlds: []\ntick-budget-ms: 1000",
        )) shouldThrow<IllegalArgumentException> { config(invalid) }
    }

    test("one proof identifies both chunks and belongs only to its creator for two minutes") {
        val id = ChunkId(UUID.randomUUID(), -2, 1)
        val pair = Selection(id, UUID.randomUUID())
        val proof = Preview(pair, TerrainDiff(emptyList(), emptyList()), "owner", 1, "token")
        proof.valid("owner", "token", 1) shouldBe true
        proof.valid("other", "token", 1) shouldBe false
        proof.valid("owner", "other", 1) shouldBe false
        proof.valid("owner", "token", 1 + TimeUnit.MINUTES.toNanos(2)) shouldBe false
        pair.contains(id) shouldBe true
        pair.contains(id.copy(world = pair.source)) shouldBe true
        pair.contains(id.copy(x = -3)) shouldBe false
    }

    test("compensation accepts only the version ArcRegen wrote") {
        val change = Change(1, -3, 5, "old", "new")
        change.direction(false) shouldBe change
        change.direction(true) shouldBe Change(1, -3, 5, "new", "old")
        change.direction(true).direction(true) shouldBe change
    }

    test("negative height, top corner, biome grid, limits and changed sculk") {
        MockBukkitTestRuntime.open().use {
            val stone = Material.STONE.createBlockData()
            val marker = Material.MAGENTA_CONCRETE.createBlockData()
            val sensor = Material.SCULK_SENSOR.createBlockData()
            fun image(modified: Boolean, sculk: Boolean = false): ChunkSnapshot {
                return Proxy.newProxyInstance(javaClass.classLoader, arrayOf(ChunkSnapshot::class.java)) { _, method, args ->
                    when (method.name) {
                        "getX" -> -5
                        "getZ" -> 42
                        "getBlockData" -> when {
                            args.toList() == listOf(0, -4, 0) && sculk -> sensor
                            modified && (args.toList() == listOf(0, -4, 0) || args.toList() == listOf(15, -1, 15)) -> marker
                            else -> stone
                        }
                        "getBiome" -> if (modified && args.toList() == listOf(8, -4, 4)) Biome.DESERT else Biome.PLAINS
                        else -> error(method.name)
                    }
                } as ChunkSnapshot
            }
            val a = image(true)
            val b = image(false)
            val diff = TerrainDiff.compare(a, b, -4, 0, config())
            diff.blocks shouldBe listOf(Change(0, -4, 0, marker, stone), Change(15, -1, 15, marker, stone))
            diff.biomes shouldBe listOf(Change(8, -4, 4, Biome.DESERT, Biome.PLAINS))
            TerrainDiff.compare(b, b, -4, 0, config()).size shouldBe 0
            shouldThrow<IllegalStateException> {
                TerrainDiff.compare(a, b, -4, 0, config().copy(maxBlocks = 1))
            }.message shouldBe "block_change_limit"
            shouldThrow<IllegalStateException> {
                TerrainDiff.compare(a, b, -4, 0, config().copy(maxBiomes = 0))
            }.message shouldBe "biome_change_limit"
            shouldThrow<IllegalStateException> {
                TerrainDiff.compare(image(true, sculk = true), b, -4, 0, config())
            }.message shouldBe "block_entity"
        }
    }
})
