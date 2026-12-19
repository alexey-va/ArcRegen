package ru.arc.regen

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import org.bukkit.configuration.file.YamlConfiguration

class QueuePaceTest : FunSpec({
    test("only the confirmed queue can use the adaptive budget and configurable read ahead") {
        val config = YamlConfiguration().apply {
            set("worlds", listOf(mapOf("target" to "vanilla", "reference" to "reference", "inactivity-hours" to 720)))
            set("managed-vanilla", true)
            set("tick-budget-ms", 2)
        }
        val original = RegenSettings.read(config)
        original.queueSpeed() shouldBe QueueSpeed(40, false, 2_000_000, 0)
        config.set("adaptive-queue", true)
        original.reloadedSpeed(config) shouldBe QueueSpeed(40, true, 10_000_000, 4)
        config.set("queue-tick-budget-ms", 1)
        config.set("queue-prefetch", 8)
        config.set("queue-interval-ticks", 120)
        original.reloadedSpeed(config) shouldBe QueueSpeed(120, true, 1_000_000, 8)
        queueGuardKey(original, true, false, "1.21.11") shouldBe
            queueGuardKey(RegenSettings.read(config), true, false, "1.21.11")
        original.tickNanos shouldBe 2_000_000L
        for ((key, value) in listOf("queue-tick-budget-ms" to 0, "queue-tick-budget-ms" to 11,
            "queue-prefetch" to -1, "queue-prefetch" to 9, "queue-prefetch" to "4",
            "queue-interval-ticks" to 19, "claim-radius" to 0, "tick-budget-ms" to 4, "require-lands" to true,
            "worlds" to listOf(mapOf("target" to "vanilla", "reference" to "other")))) {
            val saved = config.get(key)
            config.set(key, value)
            shouldThrow<IllegalArgumentException> { original.reloadedSpeed(config) }
            config.set(key, saved)
        }
    }

    test("existing configs keep their exact interval and enabling adaptation leaves guard identity intact") {
        val config = YamlConfiguration().apply {
            set("worlds", listOf(mapOf("target" to "vanilla", "reference" to "reference", "inactivity-hours" to 720)))
            set("managed-vanilla", true)
            set("queue-interval-ticks", 43)
        }
        val original = RegenSettings.read(config)
        original.adaptiveQueue shouldBe false
        val fixed = QueuePace(original.interval, original.adaptiveQueue)
        fixed.pollTicks shouldBe 43L
        repeat(30) { fixed.allow(7.0, 20.0, true) shouldBe true }
        fixed.multiplier shouldBe 1
        fixed.allow(40.01, 20.0, true) shouldBe false
        fixed.allow(40.0, 19.0, true) shouldBe true
        config.set("adaptive-queue", true)
        val adaptive = RegenSettings.read(config)
        adaptive shouldBe original.copy(adaptiveQueue = true)
        queueGuardKey(adaptive, true, false, "1.21.11") shouldBe queueGuardKey(original, true, false, "1.21.11")
        config.set("adaptive-queue", "true")
        shouldThrow<IllegalStateException> { RegenSettings.read(config) }
    }

    test("an adaptive 40 tick pass ramps up to one admission per tick, never multiple jobs") {
        val pace = QueuePace(40, true)
        pace.pollTicks shouldBe 1L
        val starts = (1..1800).filter { tick ->
            val allowed = pace.allow(30.0, 20.0, true)
            pace.multiplier shouldBe listOf(1, 2, 4, 8, 20, 40)[minOf(5, tick / 100)]
            allowed
        }
        starts.first() shouldBe 40
        starts.filter { it > 500 } shouldBe (501..1800).toList()
    }

    test("either load signal cuts the rate immediately, recovery requires sustained headroom") {
        val pace = QueuePace(40, true)
        repeat(500) { pace.allow(10.0, 20.0, false) }
        for ((mspt, tps, rate) in listOf(
            Triple(43.01, 20.0, 20), Triple(43.0, 17.99, 8), Triple(55.01, 20.0, 4),
            Triple(60.0, 15.99, 1),
        )) {
            pace.allow(mspt, tps, false)
            pace.multiplier shouldBe rate
        }
        repeat(99) { pace.allow(10.0, 20.0, false) }
        pace.allow(65.0, 15.0, true) shouldBe true
        repeat(99) { pace.allow(10.0, 20.0, false) }
        pace.multiplier shouldBe 1
        pace.allow(10.0, 20.0, false)
        pace.multiplier shouldBe 2
        repeat(400) { pace.allow(10.0, 20.0, false) }
        pace.multiplier shouldBe 40
        pace.allow(12.0, 18.9, false)
        pace.multiplier shouldBe 20
    }

    test("overload and invalid metrics block work and discard accumulated credit") {
        for ((mspt, tps) in listOf(65.1 to 20.0, 5.0 to 14.99, Double.NaN to 20.0, 1.0 to Double.NaN)) {
            val pace = QueuePace(40, true)
            repeat(520) { pace.allow(9.0, 20.0, false) shouldBe false }
            pace.allow(mspt, tps, true) shouldBe false
            pace.multiplier shouldBe 0
            repeat(39) { pace.allow(65.0, 15.0, true) shouldBe false }
            pace.allow(65.0, 15.0, true) shouldBe true
            pace.multiplier shouldBe 1
        }
    }

    test("slow jobs do not queue catch-up bursts and non-divisible intervals round up") {
        for (base in listOf(20L, 39L, 40L, 41L, 72000L)) {
            val pace = QueuePace(base, true)
            repeat((base + 500).toInt()) { pace.allow(10.0, 20.0, false) shouldBe false }
            pace.allow(10.0, 20.0, true) shouldBe true
            val polls = ((base + 39) / 40).toInt()
            repeat(polls - 1) { pace.allow(10.0, 20.0, true) shouldBe false }
            pace.allow(10.0, 20.0, true) shouldBe true
        }
    }
})
