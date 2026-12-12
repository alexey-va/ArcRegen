package ru.arc.regen

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.bukkit.entity.Player
import org.bukkit.util.BoundingBox
import java.util.UUID

class RegenCommandTest : FunSpec({
    val world = UUID.randomUUID()
    val ref = UUID.randomUUID()
    val zone = RegenArea.radius(-1, -17, 1)
    val selection = Selection(world, ref, zone, force = true, radius = true)
    val id = zone.chunk(world, 4)
    val approved = mapOf(id to "digest")
    fun force(owner: String) = Preview(selection, approved, owner, claims = mapOf(id to ClaimStatus(lands = true, fingerprint = "owner")))

    test("the executing admin keeps their feet, head and support on both sides of a block edge") {
        val box = BoundingBox(-0.2, 65.0, 7.1, 0.4, 66.8, 7.7)
        for (x in -1..0) for (y in 64..66) box.touchesBlock(x, y, 7) shouldBe true
        box.touchesBlock(0, 63, 7) shouldBe false
        box.touchesBlock(0, 67, 7) shouldBe false
        box.touchesBlock(1, 65, 7) shouldBe false
        box.touchesBlock(0, 65, 8) shouldBe false
    }

    test("whole chunks in a square centred on the block even at negative boundaries") {
        zone.count shouldBe 9
        zone.label shouldBe "X=-32..15 Z=-48..-1"
        id shouldBe ChunkId(world, -1, -2)
        (0 until zone.count).map { zone.clip(zone.chunk(world, it)) }.distinct() shouldBe listOf(Clip())
        RegenArea.radius(-16, 15, 0) shouldBe RegenArea.chunk(-1, 0)
        RegenArea.radius(16, 16, 2).count shouldBe 25
        RegenArea.radius(15, -16, 15).count shouldBe 961
        for (invalid in listOf(-1, 16, Int.MIN_VALUE, Int.MAX_VALUE)) {
            shouldThrow<IllegalArgumentException> { RegenArea.radius(0, 0, invalid) }
        }
        shouldThrow<IllegalArgumentException> { RegenArea.radius(29_999_983, 0, 1) }
        shouldThrow<IllegalArgumentException> { RegenArea.radius(Int.MIN_VALUE, 0, 0) }
    }

    test("force and immediate are distinct modes and can never be combined") {
        for (label in listOf("r", "radius", "R")) {
            val parsed = RegenCommand.parse(arrayOf(label, "2", "--force"))
            parsed.action shouldBe "radius"
            parsed.args shouldBe listOf(label, "2")
            parsed.force shouldBe true
            parsed.now shouldBe false
        }
        RegenCommand.parse(arrayOf("radius", "vanilla", "-18", "2", "1", "--now")).now shouldBe true
        for (line in listOf("r 0 --now --force", "r 1 --force --now", "area --force 1",
            "r 1 --force --force", "apply code --now", "prepare w r --force", "cancel --force")) {
            shouldThrow<IllegalArgumentException> { RegenCommand.parse(line.split(" ").toTypedArray()) }
        }
        shouldThrow<IllegalStateException> { RegenCommand.parse(arrayOf("r", "2", "--forc")) }
    }

    test("force requires both permissions even for a namespaced command") {
        val player = mockk<Player>()
        for (admin in listOf(false, true)) for (force in listOf(false, true)) {
            every { player.hasPermission(ADMIN) } returns admin
            every { player.hasPermission(FORCE) } returns force
            player.mayRestore(false) shouldBe admin
            player.mayRestore(true) shouldBe (admin && force)
        }
        suggestions(arrayOf("r", "1", "--"), false) shouldBe listOf("--now")
        suggestions(arrayOf("r", "1", "--f"), true) shouldBe listOf("--force")
    }

    test("a dangerous plan must cover every chunk with readable claim data") {
        shouldThrow<IllegalArgumentException> { Preview(selection, approved, "player") }
        shouldThrow<IllegalArgumentException> {
            Preview(selection, approved, "player", claims = mapOf(id to ClaimStatus(rejection = "lands_unavailable")))
        }
    }

    test("codes bind the player, selection and explicit confirmation mode independently") {
        val one = force("alice")
        val two = Preview(selection.copy(force = false), approved, "bob")
        val pending = Confirmations()
        pending.save(one)
        pending.save(two)
        CONFIRM_COMMAND.matches(one.confirm) shouldBe true
        one.confirm shouldBe "/arcregen apply ${one.token} --force"
        two.confirm shouldBe "/arcregen apply ${two.token}"
        shouldThrow<IllegalArgumentException> { pending.requirePlan("alice", one.token, false) }
        shouldThrow<IllegalArgumentException> { pending.requirePlan("bob", two.token, true) }
        shouldThrow<IllegalStateException> { pending.requirePlan("bob", one.token, true) }
        shouldThrow<IllegalStateException> { pending.requirePlan("console", one.token, true) }
        pending.requirePlan("alice", one.token, true) shouldBe one
        pending.drop("alice") shouldBe true
        shouldThrow<IllegalStateException> { pending.requirePlan("alice", one.token, true) }
        pending.requirePlan("bob", two.token, false) shouldBe two
        pending.touch(id.copy(world = ref))
        two.invalidated(id) shouldBe true
        pending.drop("bob") shouldBe true
        pending.pending shouldBe false
    }

    test("an expired preview does not pause automation and cannot be confirmed") {
        val plans = Confirmations()
        val expired = Preview(selection.copy(force = false), approved, "console", System.nanoTime() - 601_000_000_000L)
        plans.save(expired)
        plans.pending shouldBe false
        shouldThrow<IllegalStateException> { plans.requirePlan("console", expired.token, false) }
    }
})
