package ru.arc.regen

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import org.bukkit.ChunkSnapshot
import org.bukkit.Material
import org.bukkit.block.Biome
import org.bukkit.block.data.type.Leaves
import org.bukkit.configuration.file.YamlConfiguration
import ru.arc.paper.testing.MockBukkitTestRuntime
import java.lang.reflect.Proxy
import java.util.UUID
import java.util.concurrent.TimeUnit

class RegenTest : FunSpec({
    fun config(yaml: String = "worlds: []") = RegenSettings.read(YamlConfiguration().apply { loadFromString(yaml) })

    test("automatic regeneration requires an explicit timer and reference") {
        config().rules shouldBe emptyList()
        config("worlds: []\nmax-block-changes: 1\nmax-biome-changes: 0") shouldBe config()
        val rule = config("worlds: [{target: w, reference: r, inactivity-hours: 1}]").rules.single()
        rule.inactivity shouldBe 3600000L
        rule.expireContainers shouldBe false
        val expiring = config("worlds: [{target: w, reference: r, inactivity-hours: 720, expire-containers: true}]")
        expiring.rules.single().expireContainers shouldBe true
        expiring.rules.single().inactivity shouldBe TimeUnit.DAYS.toMillis(30)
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
            "worlds: [{target: w, reference: r, expire-containers: true}]",
            "worlds: [{target: w, reference: r, inactivity-hours: 0, expire-containers: true}]",
            "worlds: [{target: w, reference: r, inactivity-hours: 720, expire-containers: 'true'}]",
            "worlds: []\nclaim-radius: -1",
            "worlds: []\ntick-budget-ms: 1000",
        )) shouldThrow<IllegalArgumentException> { config(invalid) }
    }

    test("a native region is exactly 32 by 32 chunks, including entirely negative ones") {
        val world = UUID.randomUUID()
        val region = RegenArea.region(-1, 2)
        region.count shouldBe 1024
        region.label shouldBe "X=-512..-1 Z=1024..1535"
        region.chunk(world, 0) shouldBe ChunkId(world, -32, 64)
        region.chunk(world, 1023) shouldBe ChunkId(world, -1, 95)
        (0 until region.count).map { region.chunk(world, it) }.toSet().size shouldBe 1024
        for (invalid in listOf(Int.MIN_VALUE, Int.MAX_VALUE)) {
            shouldThrow<IllegalArgumentException> { RegenArea.region(invalid, 0) }
            shouldThrow<IllegalArgumentException> { RegenArea.chunk(0, invalid) }
        }
        shouldThrow<IllegalArgumentException> { RegenArea.area(-1, 0, 511, 511) }
        shouldThrow<IllegalArgumentException> { RegenArea.area(-29999000, -29999000, 29999000, 29999000) }
    }

    test("reverse the corners, floor negative columns and keep every outside block and partial biome cell") {
        val world = UUID.randomUUID()
        val area = RegenArea.area(31, 7, -1, 7)
        area.count shouldBe 3
        area.clip(area.chunk(world, 0)) shouldBe Clip(15, 7, 15, 7)
        area.clip(area.chunk(world, 2)) shouldBe Clip(0, 7, 15, 7)
        val pair = Selection(world, UUID.randomUUID(), area)
        val first = area.chunk(world, 0)
        val second = area.chunk(world, 1)
        val proof = Preview(pair, mapOf(first to "first", second to "second"), "console", 0, "test")
        proof.touch(first.copy(world = pair.source))
        proof.invalidated(first) shouldBe true
        proof.invalidated(second) shouldBe false
        proof.valid("console", "test", TimeUnit.MINUTES.toNanos(9)) shouldBe true
        proof.valid("console", "test", TimeUnit.MINUTES.toNanos(10)) shouldBe false
    }

    test("managed mode requires a bound world and protection settings must be correctly typed") {
        val managed = config("worlds: [{target: vanilla, reference: ref}]\nmanaged-vanilla: true\nrequire-lands: true\nrequired-block-providers: [Cities]")
        managed.boundOnly shouldBe true
        managed.requireLands shouldBe true
        managed.blockProviders shouldBe setOf("Cities")
        shouldThrow<IllegalArgumentException> { config("worlds: []\nmanaged-vanilla: true") }
        shouldThrow<IllegalStateException> { config("worlds: []\nrequire-lands: 'true'") }
        shouldThrow<IllegalStateException> { config("worlds: false") }
        shouldThrow<IllegalArgumentException> { config("worlds: []\nrequired-block-providers: [true]") }
    }

    test("one proof identifies both chunks and belongs only to its creator for two minutes") {
        val id = ChunkId(UUID.randomUUID(), -2, 1)
        val pair = Selection(id.world, UUID.randomUUID(), RegenArea.chunk(id.x, id.z))
        val proof = Preview(pair, mapOf(id to "snapshot"), "owner", 1, "token")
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

    test("only the saved queue ignores distance differences between supported natural leaves") {
        MockBukkitTestRuntime.open().use {
            fun leaf(d: Int, type: Material = Material.SPRUCE_LEAVES) =
                (type.createBlockData() as Leaves).apply { distance = d }
            val live = leaf(2)
            val reference = leaf(3)
            fun image(data: Leaves) = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(ChunkSnapshot::class.java)) { _, method, _ ->
                when (method.name) {
                    "getX", "getZ" -> 0
                    "getBlockData" -> data
                    else -> error(method.name)
                }
            } as ChunkSnapshot
            fun diff(queued: Boolean) = TerrainDiff.compare(image(live), image(reference), 0, 4,
                Clip(0, 0, 0, 0), queued = queued)
            diff(true).size shouldBe 0
            diff(false).blocks.size shouldBe 4
            live.distance shouldBe 2
            derivedLeafDistance(live, leaf(7)) shouldBe false
            derivedLeafDistance(leaf(7), reference) shouldBe false
            derivedLeafDistance(live, leaf(3, Material.OAK_LEAVES)) shouldBe false
            derivedLeafDistance(live, leaf(3).apply { isWaterlogged = true }) shouldBe false
            derivedLeafDistance(live, leaf(3).apply { isPersistent = true }) shouldBe false
            derivedLeafDistance(leaf(2).apply { isPersistent = true }, leaf(3).apply { isPersistent = true }) shouldBe false
            derivedLeafDistance(live, Material.AIR.createBlockData()) shouldBe false
        }
    }

    test("air variants are skipped without hiding a real block in the same section") {
        MockBukkitTestRuntime.open().use {
            val air = Material.AIR.createBlockData()
            val cave = Material.CAVE_AIR.createBlockData()
            val log = Material.OAK_LOG.createBlockData()
            fun image(reference: Boolean) = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(ChunkSnapshot::class.java)) { _, method, args ->
                when (method.name) {
                    "getX", "getZ" -> 0
                    "getBlockData" -> if (!reference) air else if (args[1] == 3) log else cave
                    else -> error(method.name)
                }
            } as ChunkSnapshot
            for (queued in listOf(false, true)) {
                val diff = TerrainDiff.compare(image(false), image(true), 0, 4,
                    Clip(2, 7, 2, 7), queued = queued)
                diff.blocks shouldBe listOf(Change(2, 3, 7, air, log))
                val same = diff.copy(blocks = listOf(diff.blocks.single().copy(before = cave)))
                same.digest() shouldBe diff.digest()
                val wet = diff.copy(blocks = listOf(diff.blocks.single().copy(before = Material.WATER.createBlockData())))
                (wet.digest() == diff.digest()) shouldBe false
            }
        }
    }

    test("manual, forced and queued restores include all changes across a full-height chunk") {
        MockBukkitTestRuntime.open().use {
            fun image(type: Material, biome: Biome): ChunkSnapshot {
                val data = type.createBlockData()
                return Proxy.newProxyInstance(javaClass.classLoader, arrayOf(ChunkSnapshot::class.java)) { _, method, _ ->
                    when (method.name) {
                        "getX", "getZ" -> 0
                        "getBlockData" -> data
                        "getBiome" -> biome
                        else -> error(method.name)
                    }
                } as ChunkSnapshot
            }
            val before = image(Material.AIR, Biome.PLAINS)
            val source = image(Material.STONE, Biome.DESERT)
            for ((force, queued) in listOf(true to false, false to false, false to true)) {
                val diff = TerrainDiff.compare(before, source, -64, 320, force = force, queued = queued)
                diff.blocks.size shouldBe 98_304
                diff.biomes.size shouldBe 1_536
                diff.blocks.last().y shouldBe 319
                diff.biomes.last().y shouldBe 316
            }
        }
    }

    test("negative height, top corner, biome grid and changed sculk") {
        MockBukkitTestRuntime.open().use {
            val stone = Material.STONE.createBlockData()
            val marker = Material.MAGENTA_CONCRETE.createBlockData()
            fun image(modified: Boolean, special: Material? = null): ChunkSnapshot {
                val data = special?.createBlockData()
                return Proxy.newProxyInstance(javaClass.classLoader, arrayOf(ChunkSnapshot::class.java)) { _, method, args ->
                    when (method.name) {
                        "getX" -> -5
                        "getZ" -> 42
                        "getBlockType" -> data?.material?.takeIf { args.toList() == listOf(0, -4, 0) } ?: Material.STONE
                        "getBlockData" -> when {
                            args.toList() == listOf(0, -4, 0) && data != null -> data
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
            val diff = TerrainDiff.compare(a, b, -4, 0)
            diff.blocks shouldBe listOf(Change(0, -4, 0, marker, stone), Change(15, -1, 15, marker, stone))
            diff.biomes shouldBe listOf(Change(8, -4, 4, Biome.DESERT, Biome.PLAINS))
            TerrainDiff.compare(b, b, -4, 0).size shouldBe 0
            val fixed = setOf(tileKey(0, -4, 0), tileKey(11, -1, 5))
            val protected = TerrainDiff.compare(a, b, -4, 0, preserved = fixed)
            protected.protectedTiles shouldBe 1
            protected.blocks shouldBe diff.blocks.takeLast(1)
            protected.biomes.size shouldBe 0
            TerrainDiff.compare(a, b, -4, 0, Clip(0, 0, 0, 0)).blocks shouldBe diff.blocks.take(1)
            TerrainDiff.compare(a, b, -4, 0, Clip(8, 4, 10, 7)).size shouldBe 0
            TerrainDiff.compare(a, b, -4, 0, Clip(8, 4, 11, 7)).biomes shouldBe diff.biomes
            (diff.digest() == diff.copy(blocks = diff.blocks.reversed()).digest()) shouldBe false
            val drift = diff.copy(blocks = diff.blocks.drop(1), biomes = emptyList())
            (diff.digest() == drift.digest()) shouldBe false
            diff.digest(force = true) shouldBe drift.digest(force = true)
            val changedTiles = diff.copy(containers = diff.blocks.take(1))
            (diff.digest(true) == changedTiles.digest(true)) shouldBe false
            (changedTiles.digest(true) == diff.copy(containers = diff.blocks.takeLast(1)).digest(true)) shouldBe false
            (diff.digest() == TerrainDiff.compare(b, a, -4, 0).digest()) shouldBe false
            shouldThrow<IllegalStateException> {
                TerrainDiff.compare(image(true, Material.SCULK_SENSOR), b, -4, 0)
            }.message shouldBe "block_entity"

            // A newly generated reference can have a nest in BlockData and an empty tile list.
            val nest = image(false, Material.BEE_NEST)
            val retry = TerrainDiff.compare(image(true, Material.SCULK_SENSOR), nest, -4, 0,
                tileTypes = setOf(Material.SCULK_SENSOR, Material.BEE_NEST),
                queued = true, claimsOnly = true)
            retry.containers.single().before.material shouldBe Material.SCULK_SENSOR
            retry.containers.single().after.material shouldBe Material.BEE_NEST
            retry.blocks shouldBe diff.blocks.takeLast(1)
            retry.biomes shouldBe diff.biomes
            shouldThrow<IllegalArgumentException> {
                TerrainDiff.compare(a, nest, -4, 0, tileTypes = setOf(Material.BEE_NEST), claimsOnly = true)
            }
            val tiles = setOf(Material.BEE_NEST, Material.BELL, Material.CHEST, Material.OAK_SIGN)
            val forced = TerrainDiff.compare(a, nest, -4, 0, tileTypes = tiles, force = true)
            forced.blocks shouldBe diff.blocks.takeLast(1)
            forced.protectedTiles shouldBe 1
            TerrainDiff.compare(nest, a, -4, 0, tileTypes = tiles, force = true)
                .blocks shouldBe diff.blocks.takeLast(1).map { it.direction(true) }
            shouldThrow<IllegalStateException> {
                TerrainDiff.compare(a, nest, -4, 0, tileTypes = tiles)
            }.message shouldBe "reference_block_entity"
            val chest = image(false, Material.CHEST)
            TerrainDiff.compare(a, chest, -4, 0, expireContainers = true, tileTypes = tiles, force = true)
                .containers.single().after.material shouldBe Material.CHEST
            TerrainDiff.compare(a, chest, -4, 0, tileTypes = tiles, force = true)
                .containers.size shouldBe 0
        }
    }
})
