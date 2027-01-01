package ru.arc.regen

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.bukkit.configuration.file.YamlConfiguration
import org.bukkit.plugin.java.JavaPlugin
import ru.arc.core.LifecycleTaskScope
import ru.arc.paper.testing.MockBukkitTestRuntime
import java.nio.ByteBuffer
import java.nio.file.Files
import java.util.BitSet
import java.util.UUID
import java.util.concurrent.TimeUnit.SECONDS
import java.util.logging.Logger
import java.util.zip.CRC32C
import kotlin.io.path.createTempDirectory

class QueuePlanTest : FunSpec({
    val target = UUID(1, 2)
    val reference = UUID(3, 4)
    fun region(x: Int, z: Int, vararg bits: Int) = SavedRegion(x, z, BitSet().apply { bits.forEach { set(it) } })
    fun plan() = QueuePlan(target, reference, 555L,
        listOf(region(-2, -1, 0, 1023), region(0, 0), region(11, 1, 15, 33)), 5, 6, 7, 4, guardKey = 831L)

    test("a read hint follows the filtered mask, never retries or crosses a region boundary") {
        val p = plan()
        p.following(0, 4) shouldBe listOf(p.chunk(1023))
        p.following(1023, 4) shouldBe emptyList()
        p.next() shouldBe 0
        val advanced = p.advance(0, QueueResult.DEFERRED)
        advanced.following(0, 4) shouldBe emptyList()
        advanced.next() shouldBe 1023
        advanced.following(1023, 4) shouldBe emptyList()
    }

    test("read ahead stops at the requested bound, skips holes and can be disabled") {
        val p = plan().copy(regions = listOf(region(0, 0, 0, 1, 5, 6, 8, 11)), total = 6)
        p.following(0, 0) shouldBe emptyList()
        p.following(0, 4) shouldBe listOf(1, 5, 6, 8).map(p::chunk)
        p.following(6, 8) shouldBe listOf(8, 11).map(p::chunk)
        p.next() shouldBe 0
    }

    test("whole columns must fit both fractional borders, including the negative edge") {
        whollyInside(0, 0, 0.0, 0.0, 31.0) shouldBe false
        whollyInside(-1, -1, 0.0, 0.0, 31.0) shouldBe false
        whollyInside(0, 0, 0.0, 0.0, 32.0) shouldBe true
        whollyInside(-1, -1, 0.0, 0.0, 32.0) shouldBe true
        whollyInside(0, 0, 8.25, 8.0, 16.0) shouldBe false
        whollyInside(0, 0, 8.0, 8.0, 16.0) shouldBe true
        whollyInside(-468, 467, 0.0, 0.0, 15000.0) shouldBe true
        whollyInside(-469, 467, 0.0, 0.0, 15000.0) shouldBe false
        whollyInside(-468, 468, 0.0, 0.0, 15000.0) shouldBe false
    }

    test("policy binding detects missing optional providers and a smaller buffer") {
        val settings = RegenSettings.read(YamlConfiguration().apply {
            set("worlds", emptyList<String>())
        })
        val key = queueGuardKey(settings, true, true, "1.21.11")
        key shouldBe -6031155012452980303L // 0.6.3
        (key == queueGuardKey(settings, true, false, "1.21.11")) shouldBe false
        (key == queueGuardKey(settings, false, true, "1.21.11")) shouldBe false
        (key == queueGuardKey(settings.copy(claimRadius = 0), true, true, "1.21.11")) shouldBe false
        (key == queueGuardKey(settings.copy(blockProviders = setOf("ArcCivs")), true, true, "1.21.11")) shouldBe false
        val current = queueGuardKey(settings, true, true, "26.3")
        for (old in listOf(plan(), plan().advance(0, QueueResult.DEFERRED))) {
            val bytes = encodePlan(old.copy(guardKey = key))
            val saved = decodePlan(bytes)
            saved.matches(target, reference, key) shouldBe true
            saved.matches(target, reference, current) shouldBe false
            saved.matches(target, UUID.randomUUID(), key) shouldBe false
            saved.matches(target, null, key) shouldBe false
            saved.matches(UUID.randomUUID(), reference, key) shouldBe false
            encodePlan(saved).contentEquals(bytes) shouldBe true
        }
    }

    test("a 1.21.11 pass after a version change remains paused and byte-for-byte recoverable") {
        MockBukkitTestRuntime.open().use { paper ->
            val world = paper.addSimpleWorld("vanilla")
            val source = paper.addSimpleWorld("reference")
            val settings = RegenSettings.read(YamlConfiguration().apply {
                set("managed-vanilla", true)
                set("worlds", listOf(mapOf("target" to "vanilla", "reference" to "reference", "inactivity-hours" to 720)))
            })
            val root = createTempDirectory("arcregen-migration-")
            val plugin = mockk<JavaPlugin> {
                every { dataPath } returns root
                every { logger } returns Logger.getAnonymousLogger()
                every { server.minecraftVersion } returns "26.3"
                every { server.pluginManager.isPluginEnabled(any<String>()) } returns false
            }
            val engine = mockk<RegenEngine>(relaxed = true) {
                every { blockProviders.names() } returns emptySet()
            }
            val tasks = mockk<LifecycleTaskScope> { every { token() } returns mockk() }
            val queue = WorldQueue(plugin, tasks, settings, mockk(), engine)
            try {
                val old = plan().advance(0, QueueResult.DEFERRED).copy(target = world.uid, reference = source.uid,
                    guardKey = queueGuardKey(settings, false, false, "1.21.11"))
                val file = queueStore(root)
                file.write(old)
                val bytes = Files.readAllBytes(file.path)
                queue.attach(queue.load().get(5, SECONDS), mockk())
                queue.holdsAutomatic shouldBe true
                queue.status().contains("queue rebuild") shouldBe true
                shouldThrow<IllegalStateException> {
                    queue.command(listOf("queue", "resume", "vanilla", old.id)) { error("unexpected resume") }
                }.message.orEmpty().contains("queue rebuild") shouldBe true
                queue.tick()
                verify(exactly = 0) { engine.queued(any(), any(), any(), any(), any(), any()) }
                queue.closeAsync().get(5, SECONDS)
                Files.readAllBytes(file.path).contentEquals(bytes) shouldBe true
            } finally {
                queue.closeAsync().get(5, SECONDS)
                root.toFile().deleteRecursively()
            }
        }
    }

    test("filter counts only present chunks inside the border and outside both claim systems") {
        val seen = mutableListOf<Pair<Int, Int>>()
        val f = QueueFilter(listOf(region(-1, -1, 0, 1, 32, 99, 1023), region(0, 1, 0))) { x, z ->
            seen.add(x to z)
            when (x to z) {
                -32 to -32 -> "outside_border"
                -31 to -32 -> "lands_claim"
                -32 to -31 -> "worldguard_region"
                else -> null
            }
        }
        while (!f.step()) Unit
        seen shouldBe listOf(-32 to -32, -31 to -32, -32 to -31, -29 to -29, -1 to -1, 0 to 32)
        f.inspected shouldBe 6
        f.finish(target, reference, 55) shouldBe QueuePlan(target, reference, 55,
            listOf(region(-1, -1, 99, 1023), region(0, 1, 0)), 1, 1, 1, 3)
    }

    test("a failed protection read cannot publish the partially built queue") {
        val f = QueueFilter(listOf(region(0, 0, 0, 1, 2))) { x, _ -> if (x == 1) "lands_unavailable" else null }
        f.step() shouldBe false
        shouldThrow<IllegalStateException> { f.step() }
        shouldThrow<IllegalStateException> { f.finish(target, reference, 500) }
    }

    test("persistent progress crosses sparse and empty regions, halt retains the same chunk") {
        val root = createTempDirectory("arcregen-queue-")
        try {
            val store = queueStore(root)
            store.loadOrNull() shouldBe null
            var p = store.write(plan())
            p.next() shouldBe 0
            p.chunk(0) shouldBe ChunkId(target, -64, -32)
            p.advance(0, QueueResult.HALT) shouldBe p
            p = p.advance(0, QueueResult.CHANGED)
            p.next() shouldBe 1023
            p.chunk(1023) shouldBe ChunkId(target, -33, -1)
            p = p.advance(1023, QueueResult.UNCHANGED)
            store.write(p)
            queueStore(root).loadOrNull() shouldBe p
            p.next() shouldBe 2063
            p.chunk(2063) shouldBe ChunkId(target, 367, 32)
            shouldThrow<IllegalStateException> { p.advance(0, QueueResult.CHANGED) }
            p = p.advance(2063, QueueResult.SKIPPED)
            p = store.write(p.advance(2081, QueueResult.CHANGED))
            p.next() shouldBe null
            p.remaining shouldBe 0
            listOf(p.changed, p.unchanged, p.skipped) shouldBe listOf(2, 1, 1)
        } finally { root.toFile().deleteRecursively() }
    }

    test("deferred positions survive a restart and wait for one bounded pass after the ordinary list") {
        val root = createTempDirectory("arcregen-deferred-")
        try {
            val store = queueStore(root)
            val original = store.write(plan())
            String(encodePlan(original), 0, 4) shouldBe "ARQ1"
            val deferred = original.advance(0, QueueResult.DEFERRED)
            original.deferred.isEmpty shouldBe true
            deferred.remaining shouldBe 4
            deferred.next() shouldBe 1023
            val mid = store.write(deferred.advance(1023, QueueResult.CHANGED)
                .advance(2063, QueueResult.DEFERRED))
            String(encodePlan(mid), 0, 4) shouldBe "ARQ2"
            mid.deferred.cardinality() shouldBe 2
            mid.remaining shouldBe 3
            val loaded = checkNotNull(queueStore(root).loadOrNull()).resumed()
            loaded shouldBe mid
            loaded.id shouldBe original.id
            loaded.next() shouldBe 2081
            val retry = loaded.advance(2081, QueueResult.SKIPPED)
            retry.remaining shouldBe 2
            retry.next() shouldBe 0
            retry.advance(0, QueueResult.HALT) shouldBe retry
            val blocked = store.write(retry.advance(0, QueueResult.DEFERRED))
            blocked.remaining shouldBe 2
            blocked.next() shouldBe 2063
            val resumed = checkNotNull(queueStore(root).loadOrNull()).resumed()
            resumed.next() shouldBe 2063
            val exhausted = store.write(resumed.advance(2063, QueueResult.UNCHANGED))
            exhausted.next() shouldBe null
            exhausted.remaining shouldBe 1
            exhausted.deferred.cardinality() shouldBe 1
            retry.deferred.cardinality() shouldBe 2
            val again = checkNotNull(queueStore(root).loadOrNull()).resumed()
            again.next() shouldBe 0
            val guarded = again.advance(0, QueueResult.SKIPPED)
            guarded.skipped shouldBe 1
            guarded.remaining shouldBe 1
            guarded.next() shouldBe null
            val done = store.write(guarded.resumed().advance(0, QueueResult.CHANGED))
            listOf(done.changed, done.unchanged, done.skipped, done.remaining) shouldBe listOf(2, 1, 1, 0)
            done.deferred.isEmpty shouldBe true
            done.next() shouldBe null
            String(encodePlan(done), 0, 4) shouldBe "ARQ1"
        } finally { root.toFile().deleteRecursively() }
    }

    test("a legacy snapshot keeps the next unconfirmed position across halts and deferrals") {
        plan().next() shouldBe 0
        val saved = decodePlan(encodePlan(plan().advance(0, QueueResult.CHANGED)))
        saved.next() shouldBe 1023
        saved.advance(1023, QueueResult.HALT).next() shouldBe 1023
        val deferred = decodePlan(encodePlan(saved.advance(1023, QueueResult.DEFERRED)))
        deferred.next() shouldBe 2063
        val done = deferred.advance(2063, QueueResult.CHANGED).advance(2081, QueueResult.SKIPPED)
            .advance(1023, QueueResult.UNCHANGED)
        done.next() shouldBe null
        done.remaining shouldBe 0
    }

    test("a last-position deferral gets a single automatic retry and cannot spin or advance on halt") {
        val p = plan().advance(0, QueueResult.SKIPPED).advance(1023, QueueResult.CHANGED)
            .advance(2063, QueueResult.UNCHANGED).advance(2081, QueueResult.DEFERRED)
        p.next() shouldBe 2081
        val stopped = decodePlan(encodePlan(p.advance(2081, QueueResult.DEFERRED)))
        stopped.next() shouldBe null
        stopped.remaining shouldBe 1
        stopped.resumed().next() shouldBe 2081
        stopped.resumed().advance(2081, QueueResult.HALT) shouldBe p
    }

    test("a valid checksum cannot turn a completed or exhausted pass into a running one") {
        val last = plan().advance(0, QueueResult.SKIPPED).advance(1023, QueueResult.CHANGED)
            .advance(2063, QueueResult.UNCHANGED)
        val pending = last.advance(2081, QueueResult.DEFERRED)
        for ((mode, tag) in listOf(QueueMode.NORMAL to "ARQ3", QueueMode.CLAIMS_ONLY to "ARQ4")) {
            for (runnable in listOf(last, pending)) {
                val running = runnable.copy(mode = mode)
                val bytes = encodePlan(running)
                String(bytes, 0, 4) shouldBe tag
                decodePlan(bytes) shouldBe running
                bytes[3] = '1'.code.toByte()
                shouldThrow<IllegalArgumentException> { decodePlan(bytes) }
            }
            for (stopped in listOf(last.advance(2081, QueueResult.CHANGED), pending.advance(2081, QueueResult.DEFERRED))) {
                val bytes = encodePlan(stopped)
                bytes[3] = tag.last().code.toByte()
                val checksum = CRC32C().apply { update(bytes, 0, bytes.size - 4) }
                ByteBuffer.wrap(bytes).putInt(bytes.size - 4, checksum.value.toInt())
                shouldThrow<IllegalArgumentException> { decodePlan(bytes) }
            }
        }
    }

    test("reject deferred bits outside the visited mask, forged retry cursors and damaged snapshots") {
        fun bit(index: Int) = BitSet().apply { set(index) }
        val p = plan().advance(0, QueueResult.DEFERRED).advance(1023, QueueResult.CHANGED)
        for (invalid in listOf(
            p.copy(deferred = bit(1)), p.copy(deferred = bit(2063)), p.copy(deferred = bit(9999)),
            p.copy(retryFrom = 1), p.copy(retryFrom = -1), p.copy(skipped = 1),
        )) shouldThrow<IllegalArgumentException> { decodePlan(encodePlan(invalid)) }
        val bytes = encodePlan(p)
        bytes[bytes.size - 5] = 2
        shouldThrow<IllegalArgumentException> { decodePlan(bytes) }
        shouldThrow<IllegalArgumentException> { decodePlan(bytes.copyOf(bytes.size - 2)) }
    }

    test("truncation, a changed bit, duplicate regions and inconsistent counts all fail closed") {
        val p = plan()
        val b = encodePlan(p)
        shouldThrow<IllegalArgumentException> { decodePlan(b.copyOf(b.size - 1)) }
        b[94] = (b[94].toInt() xor 2).toByte()
        shouldThrow<IllegalArgumentException> { decodePlan(b) }
        for (invalid in listOf(
            p.copy(regions = listOf(p.regions.first(), p.regions.first())),
            p.copy(cursor = 1), p.copy(total = 0), p.copy(reference = target),
        )) shouldThrow<IllegalArgumentException> { decodePlan(encodePlan(invalid)) }
    }

    test("a million saved slots remain compact without making a list of chunk objects") {
        val all = List(1024) { SavedRegion(it - 512, 0, BitSet().apply { set(0, 1024) }) }
        val f = QueueFilter(all) { x, _ -> if (x < 0) "lands_claim" else null }
        while (!f.step()) Unit
        val p = f.finish(target, reference, 800)
        p.total shouldBe 524_288
        p.lands shouldBe 524_288
        val bytes = encodePlan(p)
        (bytes.size < 140_000) shouldBe true
        decodePlan(bytes).next() shouldBe 524_288
    }

    test("queue accepts neither direct-write nor force flags") {
        for (flag in listOf("--now", "--force")) {
            shouldThrow<IllegalArgumentException> { RegenCommand.parse(arrayOf("queue", "fill", "vanilla", flag)) }
            shouldThrow<IllegalArgumentException> { RegenCommand.parse(arrayOf("queue", "resume", "vanilla", flag)) }
        }
    }
})
