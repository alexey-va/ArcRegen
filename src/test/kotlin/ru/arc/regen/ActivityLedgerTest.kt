package ru.arc.regen

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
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

    test("an open persisted session delays recovery of retained keys after a crash") {
        val file = root.resolve("activity.bin")
        lateinit var beforeCrash: ByteArray
        withLedger(root, limit = 2) { ledger ->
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
