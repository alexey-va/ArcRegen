package ru.arc.regen

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import java.util.BitSet
import java.util.UUID
import kotlin.io.path.createTempDirectory

class QueuePlanTest : FunSpec({
    val target = UUID(1, 2)
    val reference = UUID(3, 4)
    fun region(x: Int, z: Int, vararg bits: Int) = SavedRegion(x, z, BitSet().apply { bits.forEach { set(it) } })
    fun plan() = QueuePlan(target, reference, 555L,
        listOf(region(-2, -1, 0, 1023), region(0, 0), region(11, 1, 15, 33)), 5, 6, 7, 4, guardKey = 831L)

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
        val settings = RegenSettings.read(org.bukkit.configuration.file.YamlConfiguration().apply {
            set("worlds", emptyList<String>())
        })
        val key = queueGuardKey(settings, true, true)
        (key == queueGuardKey(settings, true, false)) shouldBe false
        (key == queueGuardKey(settings, false, true)) shouldBe false
        (key == queueGuardKey(settings.copy(claimRadius = 0), true, true)) shouldBe false
        (key == queueGuardKey(settings.copy(blockProviders = setOf("ArcCivs")), true, true)) shouldBe false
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

    test("only the unconfirmed head of an in-progress legacy snapshot needs migration protection") {
        plan().recoveryHead() shouldBe null
        val saved = decodePlan(encodePlan(plan().advance(0, QueueResult.CHANGED)))
        saved.recoveryHead() shouldBe 1023
        saved.advance(1023, QueueResult.HALT).recoveryHead() shouldBe 1023
        val deferred = saved.advance(1023, QueueResult.DEFERRED)
        deferred.recoveryHead() shouldBe null
        deferred.next() shouldBe 2063
        val done = deferred.advance(2063, QueueResult.CHANGED).advance(2081, QueueResult.SKIPPED)
            .advance(1023, QueueResult.UNCHANGED)
        done.recoveryHead() shouldBe null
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
