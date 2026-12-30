package ru.arc.regen

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.bukkit.entity.EntityType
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
        RegenArea.radius(-1, -17, 16).count shouldBe 1_089
        for (invalid in listOf(-1, 101, Int.MIN_VALUE, Int.MAX_VALUE)) {
            shouldThrow<IllegalArgumentException> { RegenArea.radius(0, 0, invalid) }
        }
        shouldThrow<IllegalArgumentException> { RegenArea.radius(29_999_983, 0, 1) }
        shouldThrow<IllegalArgumentException> { RegenArea.radius(Int.MIN_VALUE, 0, 0) }
    }

    test("radius 100 covers whole chunks without widening area or region") {
        val square = RegenArea.radius(-1, -17, 100)
        square.width shouldBe 201
        square.count shouldBe 40_401
        square.chunk(world, 0) shouldBe ChunkId(world, -101, -102)
        square.chunk(world, square.count / 2) shouldBe id
        square.chunk(world, square.count - 1) shouldBe ChunkId(world, 99, 98)
        square.clip(square.chunk(world, 0)) shouldBe Clip()
        square.clip(square.chunk(world, square.count - 1)) shouldBe Clip()
        RegenArea.area(-512, -512, -1, -1) shouldBe RegenArea.region(-1, -1)
        shouldThrow<IllegalArgumentException> { RegenArea.area(-513, -512, -1, -1) }
    }

    test("the entire radius must fit inside both world edges") {
        val edge = RegenArea.radius(-29_998_384, 29_998_383, 100)
        edge.x1 shouldBe -29_999_984
        edge.z2 shouldBe 29_999_983
        shouldThrow<IllegalArgumentException> { RegenArea.radius(-29_998_385, 0, 100) }
        shouldThrow<IllegalArgumentException> { RegenArea.radius(0, 29_998_384, 100) }
        shouldThrow<IllegalArgumentException> { RegenArea.radius(Int.MAX_VALUE, 0, 100) }
    }

    test("queue exceptions are exact, independently selectable and require a confirmed resume") {
        fun parse(line: String) = RegenCommand.parse(line.split(" ").toTypedArray())
        val resume = "queue resume vanilla token"
        parse(resume).allowedEntities shouldBe emptySet()
        val selected = parse("$resume --allow-chest-minecarts --allow-pigs --allow-horses")
        selected.args shouldBe resume.split(" ")
        selected.force shouldBe false
        selected.now shouldBe false
        selected.allowedEntities shouldBe setOf(EntityType.PIG, EntityType.HORSE, EntityType.CHEST_MINECART)
        for ((flag, type) in queueEntityFlags) {
            parse("$resume $flag").allowedEntities shouldBe setOf(type)
        }
        queueEntityFlags["--allow-minecarts"] shouldBe EntityType.MINECART
        queueEntityFlags["--allow-oak-chest-boats"] shouldBe EntityType.OAK_CHEST_BOAT
        queueEntityFlags["--allow-nautiluses"] shouldBe EntityType.NAUTILUS
        suggestions(arrayOf("queue", "resume", "vanilla", "token", "--allow-pigs", "--allow-pig"), false) shouldBe emptyList()
        suggestions(arrayOf("queue", "resume", "vanilla", "token", "--allow-chest"), false) shouldBe listOf("--allow-chest-minecarts")
        for (invalid in listOf(
            "queue resume vanilla --allow-pigs", "queue resume --allow-pigs vanilla token",
            "$resume --allow-pigs extra", "$resume --allow-pigs --allow-pigs", "$resume --allow-pigs --force",
            "$resume --allow-all", "$resume --allow-players", "$resume --allow-chests", "$resume --allow-pig",
            "$resume --allow-pigs-and-chest-minecarts", "$resume --now",
        )) shouldThrow<IllegalArgumentException> { parse(invalid) }
        for (invalid in listOf("queue fill vanilla", "queue status", "radius 0")) {
            shouldThrow<IllegalStateException> { parse("$invalid --allow-pigs") }
        }
    }

    test("claims-only is a single explicit console queue option after the ID") {
        fun parse(input: String) = RegenCommand.parse(input.split(' ').toTypedArray())
        val resume = "queue resume vanilla token"
        parse(resume).claimsOnly shouldBe false
        val cmd = parse("$resume --claims-only")
        cmd.claimsOnly shouldBe true
        cmd.force shouldBe false
        cmd.args shouldBe resume.split(' ')
        cmd.allowedEntities shouldBe emptySet()
        suggestions(arrayOf("queue", "resume", "vanilla", "token", "--cl"), false) shouldBe listOf("--claims-only")
        suggestions(arrayOf("queue", "resume", "vanilla", "token", "--claims-only", ""), true) shouldBe emptyList()
        for (invalid in listOf(
            "queue resume vanilla --claims-only", "$resume --claims-only --force", "$resume --allow-pigs --claims-only",
            "$resume --claims-only --claims-only", "$resume --claims-only extra",
        )) shouldThrow<IllegalArgumentException> { parse(invalid) }
        for (other in listOf("queue fill vanilla", "queue rebuild vanilla token", "radius 0", "apply token")) {
            shouldThrow<IllegalStateException> { parse("$other --claims-only") }
        }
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

    test("player radius shortcuts use the current chunk and apply ordinary rules immediately") {
        val ordinary = listOf(
            emptyList<String>() to listOf("radius", "0"),
            listOf("2") to listOf("radius", "2"),
            listOf("16") to listOf("radius", "16"),
            listOf("100") to listOf("radius", "100"),
            listOf("r", "2") to listOf("r", "2"),
            listOf("R", "15", "--now") to listOf("r", "15"),
        )
        for ((input, args) in ordinary) {
            RegenCommand.parsePlayer(input.toTypedArray()) shouldBe RegenCommand("radius", args, force = false, now = true)
        }
        val forced = listOf(
            listOf("--force") to listOf("radius", "0"),
            listOf("2", "--force") to listOf("radius", "2"),
            listOf("100", "--force") to listOf("radius", "100"),
            listOf("R", "100", "--force") to listOf("r", "100"),
            listOf("radius", "2", "--force") to listOf("radius", "2"),
        )
        for ((input, args) in forced) {
            RegenCommand.parsePlayer(input.toTypedArray()) shouldBe RegenCommand("radius", args, force = true, now = false)
        }
    }

    test("legacy status and explicit previews stay read only while the short alias writes immediately") {
        RegenCommand.parsePlayer(emptyArray(), "arcregen").action shouldBe "status"
        RegenCommand.parsePlayer(emptyArray(), "regen").now shouldBe true
        RegenCommand.parsePlayer(arrayOf("r", "2"), "arcregen").now shouldBe false
        RegenCommand.parsePlayer(arrayOf("radius", "1"), "arcregen:arcregen").now shouldBe false
        RegenCommand.parsePlayer(arrayOf("r", "2", "--now"), "arcregen").now shouldBe true
        RegenCommand.parsePlayer(arrayOf("r", "2", "--force"), "arcregen").now shouldBe false
    }

    test("player full commands keep their explicit modes and console keeps its status default") {
        for (line in listOf(
            "radius vanilla -18 2 1", "r vanilla -18 2 15 original --force", "radius vanilla -18 2 1 --now",
            "preview vanilla 1 -3", "area vanilla 1 2 3 4 --force", "region vanilla 1 -3 original",
            "check vanilla 1 -3", "prepare vanilla original", "apply 123456789abc --force", "status", "cancel", "help",
        )) {
            val input = line.split(" ").toTypedArray()
            RegenCommand.parsePlayer(input) shouldBe RegenCommand.parse(input)
        }
        RegenCommand.parse(emptyArray()) shouldBe RegenCommand("status", emptyList(), force = false, now = false)
        RegenCommand.parse(arrayOf("radius", "vanilla", "-18", "2", "1")).now shouldBe false
        val full = arrayOf("radius", "vanilla", "-17", "-1", "100", "original", "--force")
        val expected = RegenCommand("radius", full.dropLast(1), force = true, now = false)
        RegenCommand.parse(full) shouldBe expected
        RegenCommand.parsePlayer(full) shouldBe expected
        shouldThrow<IllegalArgumentException> {
            RegenCommand.parse(arrayOf("radius", "vanilla", "-17", "-1", "101", "--force"))
        }.message shouldBe "Радиус — от 0 до 100 чанков"
    }

    test("player radius rejects invalid numbers, surplus arguments and mixed modes") {
        for (line in listOf(
            "-1", "101", "101 --force", "r 101", "radius vanilla 1 2 101 --force",
            "2147483648", "2.5", "2 extra", "2 1 2 3", "--force 2",
            "r", "r 2 extra", "radius x", "radius vanilla 1 2 -1", "radius vanilla 1 2 2147483648",
            "radius vanilla 1 2 1 original extra", "--force --force", "2 --force --now", "r 2 --now --force",
        )) {
            shouldThrow<IllegalArgumentException> { RegenCommand.parsePlayer(line.split(" ").toTypedArray()) }
        }
        shouldThrow<IllegalStateException> { RegenCommand.parsePlayer(arrayOf("2", "--forc")) }
    }

    test("player tab only offers radii, permitted force and explicitly prefixed commands") {
        val numbers = listOf("0", "1", "2")
        playerSuggestions(emptyArray(), false) shouldBe numbers
        playerSuggestions(arrayOf(""), true) shouldBe numbers + "--force"
        playerSuggestions(arrayOf("R", "1"), false) shouldBe listOf("1") + (10..19).map(Int::toString) + "100"
        playerSuggestions(arrayOf("10"), false) shouldBe listOf("10", "100")
        playerSuggestions(arrayOf("101"), true) shouldBe emptyList()
        playerSuggestions(arrayOf("2", "--f"), true) shouldBe listOf("--force")
        playerSuggestions(arrayOf("2", "--f"), false) shouldBe emptyList<String>()
        playerSuggestions(arrayOf("radius", "2", "--"), true) shouldBe listOf("--force")
        playerSuggestions(arrayOf("r", "16", ""), true) shouldBe listOf("--force")
        playerSuggestions(arrayOf("100", "--"), true) shouldBe listOf("--force")
        playerSuggestions(arrayOf("100", "--"), false) shouldBe emptyList()
        playerSuggestions(arrayOf("r", "101", ""), true) shouldBe emptyList()
        suggestions(arrayOf("radius", "100"), true) shouldBe listOf("100")
        val full = arrayOf("radius", "vanilla", "-17", "-1")
        suggestions(full + "10", true) shouldBe listOf("10", "100")
        playerSuggestions(full + "100", false) shouldBe listOf("100")
        suggestions(full + "100" + "--", true) shouldBe listOf("--force", "--now")
        suggestions(full + "101" + "--", true) shouldBe emptyList()
        playerSuggestions(full + "100" + "original" + "--", true) shouldBe listOf("--force")
        playerSuggestions(full + "100" + "--force" + "", true) shouldBe emptyList()
        playerSuggestions(arrayOf("sta"), true) shouldBe listOf("status")
        playerSuggestions(arrayOf("deb"), false) shouldBe emptyList()
        playerSuggestions(arrayOf("ad"), false) shouldBe listOf("admin")
        suggestions(arrayOf("deb"), true) shouldBe listOf("debug")
        suggestions(arrayOf("rel"), true) shouldBe listOf("reload")
        playerSuggestions(arrayOf("rel"), true) shouldBe emptyList()
        shouldThrow<IllegalArgumentException> { RegenCommand.parse(arrayOf("reload", "--force")) }
        playerSuggestions(arrayOf("debug", ""), true) shouldBe emptyList()
        playerSuggestions(arrayOf("ca"), true) shouldBe listOf("cancel")
        playerSuggestions(arrayOf("pre"), true) shouldBe emptyList<String>()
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

    test("a confirmation reserves only the selected chunks of its target and reference until released") {
        val plans = Confirmations()
        plans.save(force("admin"))
        plans.protects(id) shouldBe true
        plans.protects(id.copy(world = ref)) shouldBe true
        plans.protects(id.copy(world = UUID.randomUUID())) shouldBe false
        plans.protects(id.copy(x = id.x + 5)) shouldBe false
        plans.drop("admin")
        plans.protects(id) shouldBe false
        plans.save(Preview(selection, approved, "admin", created = System.nanoTime() - 3_600_000_000_000L,
            claims = mapOf(id to ClaimStatus())))
        plans.protects(id) shouldBe false
    }

    test("only the owner's ordinary block edits can be recalculated while awaiting a forced confirmation") {
        val actor = UUID.randomUUID()
        val by = actor.toString()
        val plans = Confirmations()
        val forced = Preview(selection, approved, by, claims = mapOf(id to ClaimStatus()), repeatCommand = "/regen 1 --force")
        plans.save(forced)
        shouldThrow<IllegalStateException> { plans.requirePlan(by, forced.token, true) }
        plans.touch(id, actor)
        forced.invalidated(id) shouldBe false
        plans.touch(id, UUID.randomUUID())
        forced.invalidated(id) shouldBe true
        for (other in listOf(force(by), Preview(selection.copy(force = false), approved, by))) {
            plans.save(other)
            plans.touch(id)
            other.invalidated(id) shouldBe true
        }
        val coded = force(by)
        plans.save(coded)
        plans.touch(id, actor)
        coded.invalidated(id) shouldBe true
        val safe = Preview(selection.copy(force = false), approved, by)
        plans.save(safe)
        plans.touch(id, actor)
        safe.invalidated(id) shouldBe true
    }

    test("a dangerous plan must cover every chunk with readable claim data") {
        shouldThrow<IllegalArgumentException> { Preview(selection, approved, "player") }
        shouldThrow<IllegalArgumentException> {
            Preview(selection, approved, "player", claims = mapOf(id to ClaimStatus(rejection = "lands_unavailable")))
        }
    }

    test("a repeat confirms only an identical request by the same sender in the same area for two minutes") {
        val command = "/regen 1 --force"
        val plan = Preview(selection, approved, "player", claims = mapOf(id to ClaimStatus()), repeatCommand = command)
        plan.matchesRepeat("player", selection, command) shouldBe true
        plan.matchesRepeat("other", selection, command) shouldBe false
        plan.matchesRepeat("player", selection.copy(force = false), command) shouldBe false
        plan.matchesRepeat("player", selection.copy(source = world), command) shouldBe false
        plan.matchesRepeat("player", selection.copy(target = ref), command) shouldBe false
        plan.matchesRepeat("player", selection.copy(area = RegenArea.radius(0, -17, 1)), command) shouldBe false
        plan.matchesRepeat("player", selection, "/regen 2 --force") shouldBe false
        plan.matchesRepeat("player", selection, command, plan.created + 120_000_000_000L) shouldBe false
        force("player").matchesRepeat("player", selection, command) shouldBe false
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
