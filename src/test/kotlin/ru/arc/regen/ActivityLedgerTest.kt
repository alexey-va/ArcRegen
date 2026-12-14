package ru.arc.regen

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit.SECONDS
import kotlin.io.path.createTempDirectory

class ActivityLedgerTest : FunSpec({
    lateinit var root: Path
    val world = UUID(1, 2)
    val first = ChunkId(world, -3, 5)
    val second = ChunkId(world, 1, 2)
    val third = ChunkId(world, 3, 4)

    beforeEach { root = createTempDirectory("arcregen-activity-") }
    afterEach { root.toFile().deleteRecursively() }

    val month = 30L * 24 * 60 * 60 * 1000

    test("a one-time pass waives old activity but keeps the timer and rejects later touches and lost coverage") {
        withLedger(root, limit = 2) { ledger ->
            ledger.unchangedSince(first, 150) shouldBe false
            ledger.watch(world, 50)
            ledger.touch(first, 149)
            ledger.unchangedSince(first, 150) shouldBe true
            ledger.unchangedSince(second, 150) shouldBe true
            ledger.hold(first, month, 150)?.code shouldBe "recent_activity"
            ledger.hold(second, month, 150)?.code shouldBe "history_warmup"
            ledger.touch(first, 150)
            ledger.unchangedSince(first, 150) shouldBe false
            ledger.touch(second, 162)
            ledger.touch(third, 163)
            ledger.last(first) shouldBe null
            ledger.unchangedSince(first, 150) shouldBe false
            ledger.covers(world, 150) shouldBe false
        }
    }

    test("manual and scheduled eligibility starts after 30 full days and each click restarts only its chunk") {
        withLedger(root, limit = 2) { ledger ->
            ledger.watch(world, 50)
            ledger.hold(first, month, 49 + month) shouldBe ActivityHold("history_warmup", 1)
            ledger.hold(first, month, 50 + month) shouldBe null
            ledger.hold(first, 0, 60) shouldBe null
            ledger.touch(first, 200)
            ledger.touch(first, 222)
            ledger.hold(first, month, 221 + month) shouldBe ActivityHold("recent_activity", 1)
            ledger.hold(second, month, 221 + month) shouldBe null
            ledger.hold(first, month, 222 + month) shouldBe null
            ledger.hold(first, month, 10) shouldBe ActivityHold("recent_activity", month)
        }
    }

    test("history is scoped to the world UUID and survives only continuous monitoring") {
        withLedger(root, limit = 2) { it.watch(world, 1) }
        withLedger(root, limit = 2) { ledger ->
            ledger.watch(setOf(world), month)
            ledger.hold(first, month, 1 + month) shouldBe null
            ledger.hold(first.copy(world = UUID(1, 3)), month, 1 + month) shouldBe ActivityHold("history_warmup", month)
            ledger.watch(emptySet(), month)
        }
        withLedger(root, limit = 2) { ledger ->
            ledger.watch(world, month + 10)
            ledger.hold(second, month, month + 11) shouldBe ActivityHold("history_warmup", month - 1)
        }
    }

    test("version one records do not imply that first clicks used to be tracked") {
        val old = ByteBuffer.allocate(9 + 32).putInt(0x41524731).put(1).putInt(1)
            .putLong(world.mostSignificantBits).putLong(world.leastSignificantBits)
            .putInt(first.x).putInt(first.z).putLong(10)
        Files.write(root.resolve("activity.bin"), old.array())
        withLedger(root, limit = 2) { ledger ->
            ledger.watch(world, month + 10)
            ledger.last(first) shouldBe 10L
            ledger.hold(first, month, month + 12) shouldBe ActivityHold("history_warmup", month - 2)
            ledger.hold(second, month, month + 12) shouldBe ActivityHold("history_warmup", month - 2)
        }
    }

    test("eviction or capacity reduction cannot turn an active chunk into unprotected land") {
        withLedger(root, limit = 2) { ledger ->
            ledger.watch(world, 0)
            ledger.touch(first, 100)
            ledger.touch(second, 200)
            ledger.touch(third, 300)
            ledger.last(first) shouldBe null
            ledger.hold(first, month, month + 99) shouldBe ActivityHold("history_warmup", 1)
        }
        withLedger(root, limit = 1) { ledger ->
            ledger.hold(second, month, month + 199) shouldBe ActivityHold("history_warmup", 1)
            ledger.hold(second, month, month + 200) shouldBe null
            ledger.hold(third, month, month + 200) shouldBe ActivityHold("recent_activity", 100)
        }
    }

    test("one blocked automatic candidate cannot monopolize the worker or change the inactivity clock") {
        withLedger(root, limit = 2) { ledger ->
            ledger.touch(first, 1)
            ledger.touch(second, 2)
            ledger.beginAttempt(first, month + 1) shouldBe true
            ledger.beginAttempt(first, month + 2) shouldBe false
            ledger.beginAttempt(second, month + 2) shouldBe true
            ledger.beginAttempt(first, month + 300_001) shouldBe true
            ledger.last(first) shouldBe 1L
            ledger.forget(first)
            ledger.beginAttempt(first, month * 2) shouldBe false
        }
    }

    test("evicts the least recently touched chunk and rotates independently of touches") {
        withLedger(root, limit = 2) { ledger ->
            ledger.touch(first, 10)
            ledger.touch(second, 20)
            ledger.candidates(1).toList() shouldBe listOf(first)
            ledger.touch(first, 30)
            ledger.candidates(1).toList() shouldBe listOf(second)

            ledger.touch(third, 40)
            ledger.touch(first, 25)
            ledger.last(first) shouldBe 30L
            ledger.last(second) shouldBe null
            ledger.size shouldBe 2
            ledger.candidates(10).toList() shouldBe listOf(first, third)
        }
    }

    test("stopping the scan for a protected chunk does not starve the next eligible chunk") {
        withLedger(root, limit = 2) { ledger ->
            ledger.touch(first, 10)
            ledger.touch(second, 20)
            ledger.candidates(32).first() shouldBe first
            ledger.candidates(32).first() shouldBe second
        }
    }

    test("ordinary flush writes detached records in last-touch order using the existing binary format") {
        withLedger(root, limit = 3) { ledger ->
            ledger.watch(world, 1)
            ledger.touch(first, 10)
            ledger.touch(second, 20)
            ledger.touch(first, 30)
            val flush = ledger.save()
            ledger.touch(first, 40)
            ledger.forget(second)
            ledger.watch(emptySet(), 50)
            flush.get(5, SECONDS)
            val expected = ByteBuffer.allocate(13 + 24 + 2 * 32)
                .putInt(0x41524732).put(0).putInt(2).putInt(1)
                .putLong(1).putLong(2).putLong(1)
                .putLong(1).putLong(2).putInt(second.x).putInt(second.z).putLong(20)
                .putLong(1).putLong(2).putInt(first.x).putInt(first.z).putLong(30)
            Files.readAllBytes(root.resolve("activity.bin")).contentEquals(expected.array()) shouldBe true
        }
    }

    test("duplicate retained keys still reject a damaged journal without rewriting it") {
        val damaged = ByteBuffer.allocate(13 + 2 * 32).putInt(0x41524732).put(1).putInt(2).putInt(0)
        repeat(2) { damaged.putLong(1).putLong(2).putInt(first.x).putInt(first.z).putLong(it.toLong()) }
        val file = Files.write(root.resolve("activity.bin"), damaged.array())
        val ledger = ActivityLedger(root, 2)
        try {
            val failure = shouldThrow<ExecutionException> { ledger.load().get(5, SECONDS) }
            failure.cause?.message shouldBe "Invalid activity record"
            Files.readAllBytes(file).contentEquals(damaged.array()) shouldBe true
        } finally {
            ledger.closeAsync().get(5, SECONDS)
        }
    }

    test("the clean terminal write keeps the newest activity and supports reducing capacity") {
        withLedger(root, limit = 3) { ledger ->
            ledger.touch(first, 10)
            ledger.touch(second, 20)
            ledger.save()
            ledger.touch(third, 30)
            ledger.touch(first, 40)
        }

        withLedger(root, limit = 2) { ledger ->
            ledger.last(first) shouldBe 40L
            ledger.last(second) shouldBe null
            ledger.last(third) shouldBe 30L
            ledger.candidates(10).toList() shouldBe listOf(third, first)
        }
    }

    test("an unload on a running server cannot certify inactivity during the gap") {
        val ledger = ActivityLedger(root, 2)
        ledger.start(ledger.load().get(5, SECONDS))
        ledger.watch(world, 1)
        ledger.touch(first, 2)
        ledger.closeAsync(clean = false).get(5, SECONDS)
        val boot = System.currentTimeMillis()
        withLedger(root, limit = 2) { next ->
            next.hold(first, month, boot) shouldBe ActivityHold("recent_activity", month)
            next.hold(second, month, boot) shouldBe ActivityHold("history_warmup", month)
        }
    }

    test("an open persisted session delays recovery of retained keys after a crash") {
        val file = root.resolve("activity.bin")
        lateinit var beforeCrash: ByteArray
        withLedger(root, limit = 2) { ledger ->
            ledger.watch(world, 1)
            ledger.touch(first, 10)
            ledger.save().get(5, SECONDS)
            ledger.touch(first, 20)
            ledger.touch(second, 20)
            beforeCrash = Files.readAllBytes(file)
        }
        Files.write(file, beforeCrash)

        val boot = System.currentTimeMillis()
        withLedger(root, limit = 2) { ledger ->
            (checkNotNull(ledger.last(first)) >= boot) shouldBe true
            ledger.hold(second, month, boot) shouldBe ActivityHold("history_warmup", month)
            ledger.candidates(10).toList() shouldBe listOf(first)
            ledger.last(second) shouldBe null
        }
    }
})

private fun withLedger(root: Path, limit: Int, use: (ActivityLedger) -> Unit) {
    val ledger = ActivityLedger(root, limit)
    try {
        ledger.start(ledger.load().get(5, SECONDS))
        use(ledger)
    } finally {
        ledger.closeAsync().get(5, SECONDS)
    }
}
