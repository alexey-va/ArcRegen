package ru.arc.regen

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import org.bukkit.configuration.file.YamlConfiguration

class QueuePaceTest : FunSpec({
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

    test("a healthy 40 tick queue starts at 1x, steps up twice and caps at 120 starts per minute") {
        val pace = QueuePace(40, true)
        pace.pollTicks shouldBe 5L
        val starts = (5..1600 step 5).filter { tick ->
            val allowed = pace.allow(20.0, 19.8, true)
            pace.multiplier shouldBe when {
                tick < 200 -> 1
                tick < 400 -> 2
                else -> 4
            }
            allowed
        }
        starts shouldBe (40..200 step 40).toList() + (220..400 step 20).toList() + (410..1600 step 10).toList()
    }

    test("either load signal cuts the rate before the next start and recovery needs consecutive good samples") {
        val pace = QueuePace(40, true)
        repeat(80) { pace.allow(10.0, 20.0, true) }
        pace.allow(20.01, 20.0, true) shouldBe false
        pace.multiplier shouldBe 2
        repeat(2) { pace.allow(30.0, 19.5, true) shouldBe false }
        pace.allow(30.0, 19.5, true) shouldBe true
        pace.allow(10.0, 19.49, true) shouldBe false
        pace.multiplier shouldBe 1
        repeat(39) { pace.allow(9.0, 20.0, true) }
        pace.allow(30.01, 20.0, true)
        repeat(39) { pace.allow(9.0, 20.0, true) }
        pace.multiplier shouldBe 1
        pace.allow(10.0, 19.79, true)
        pace.multiplier shouldBe 2
        repeat(40) { pace.allow(10.0, 20.0, true) }
        pace.multiplier shouldBe 4
        pace.allow(10.0, 19.79, true)
        pace.multiplier shouldBe 2
    }

    test("overload and invalid metrics block work and discard accumulated credit") {
        for ((mspt, tps) in listOf(40.1 to 20.0, 5.0 to 18.99, Double.NaN to 20.0, 1.0 to Double.NaN)) {
            val pace = QueuePace(40, true)
            repeat(80) { pace.allow(9.0, 20.0, false) shouldBe false }
            pace.allow(mspt, tps, true) shouldBe false
            pace.multiplier shouldBe 0
            repeat(7) { pace.allow(40.0, 19.0, true) shouldBe false }
            pace.allow(40.0, 19.0, true) shouldBe true
            pace.multiplier shouldBe 1
        }
    }

    test("slow jobs do not queue catch-up bursts and non-divisible intervals round up") {
        for (base in listOf(20L, 39L, 40L, 41L, 72000L)) {
            val pace = QueuePace(base, true)
            repeat((base / 5 + 81).toInt()) { pace.allow(10.0, 20.0, false) shouldBe false }
            pace.allow(10.0, 20.0, true) shouldBe true
            val polls = ((base + 19) / 20).toInt()
            repeat(polls - 1) { pace.allow(10.0, 20.0, true) shouldBe false }
            pace.allow(10.0, 20.0, true) shouldBe true
        }
    }
})
