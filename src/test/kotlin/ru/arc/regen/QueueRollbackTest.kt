package ru.arc.regen

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

class QueueRollbackTest : FunSpec({
    val edit = Change(0, 64, 0, "original", "generated")

    test("two subsequent edits survive the 398-position rollback without counting as restored") {
        val conflict = TerrainConflict()
        val rollback = QueueRollback(conflict)
        val live = MutableList(398) { if (it < 2) "external" else "generated" }
        val reverted = live.indices.reversed().count { i ->
            rollback.undo(edit, { live[i] }) { live[i] = "original" }
        }
        reverted shouldBe 396
        live.take(2) shouldBe listOf("external", "external")
        live.drop(2).all { it == "original" } shouldBe true
        rollback.changed shouldBe 2
        rollback.original shouldBe 0
        rollback.canSkip(conflict, 398, reverted, finished = true, blocked = false) shouldBe true
        rollback.canSkip(conflict, 398, reverted, finished = false, blocked = false) shouldBe false
        rollback.canSkip(conflict, 398, reverted, finished = true, blocked = true) shouldBe false
        rollback.canSkip(conflict, 398, reverted - 1, finished = true, blocked = false) shouldBe false
        rollback.canSkip(IllegalStateException(conflict.message), 398, reverted, true, false) shouldBe false
    }

    test("an already original block requires no write and is accounted for separately") {
        val conflict = TerrainConflict()
        val rollback = QueueRollback(conflict)
        rollback.undo(edit, { "original" }) { error("must not write") } shouldBe false
        rollback.original shouldBe 1
        rollback.changed shouldBe 0
        rollback.canSkip(conflict, 1, 0, true, false) shouldBe true
    }

    test("read failure, refused write, missing provider and failed readback all leave an unresolved position") {
        val conflict = TerrainConflict()
        val rollback = QueueRollback(conflict)
        shouldThrow<IllegalStateException> { rollback.undo(edit, { error("read") }) {} }.message shouldBe "read"
        shouldThrow<IllegalStateException> { rollback.undo(edit, { "generated" }) { error("protected") } }.message shouldBe "protected"
        shouldThrow<LinkageError> { rollback.undo(edit, { "generated" }) { throw LinkageError() } }
        shouldThrow<IllegalStateException> { rollback.undo(edit, { "generated" }) {} }.message shouldBe "rollback_write_failed"
        rollback.original shouldBe 0
        rollback.changed shouldBe 0
        rollback.canSkip(conflict, 4, 0, true, false) shouldBe false
    }
})
