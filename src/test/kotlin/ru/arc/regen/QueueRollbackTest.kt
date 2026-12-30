package ru.arc.regen

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.bukkit.Material
import org.bukkit.block.data.BlockData
import java.util.concurrent.CancellationException
import java.util.concurrent.RejectedExecutionException

class QueueRollbackTest : FunSpec({
    fun state(type: Material) = mockk<BlockData> { every { material } returns type }
    val original = state(Material.STONE)
    val generated = state(Material.DIRT)
    val external = state(Material.WATER)
    val edit = Change(0, 64, 0, original, generated)

    test("a compensated terrain conflict gets a new snapshot on the claims-only retry, never a claim override") {
        val conflict = TerrainConflict()
        val undo = QueueRollback(conflict)
        undo.canSkip(conflict, 1, 1, finished = true, blocked = false) shouldBe true
        retryAfterSkip(true, conflict.message) shouldBe true
        retryAfterSkip(false, conflict.message) shouldBe false
        for (code in listOf("activity", "container_viewed", "chunk_unavailable", "reference_unavailable")) {
            retryAfterSkip(true, code) shouldBe true
            retryAfterSkip(false, code) shouldBe false
        }
        for (code in listOf(null, "lands_claim", "worldguard_region", "lands_unavailable", "protected_block", "outside_border")) {
            retryAfterSkip(true, code) shouldBe false
        }
    }

    test("a failed tile or snapshot is deferred only before edits or after its own complete rollback") {
        val cause = IllegalArgumentException("shrieking")
        val failure = shouldThrow<ChunkDataFailure> { chunkData("tile write") { throw cause } }
        failure.cause shouldBe cause
        failure.operation shouldBe "tile write"
        canDeferDataFailure(failure, null, 0, 0, true, false) shouldBe true
        canDeferDataFailure(failure, failure, 18, 18, true, false) shouldBe true
        canDeferDataFailure(failure, failure, 18, 17, true, false) shouldBe false
        canDeferDataFailure(failure, failure, 18, 18, false, false) shouldBe false
        canDeferDataFailure(failure, failure, 18, 18, true, true) shouldBe false
        canDeferDataFailure(failure, cause, 18, 18, true, false) shouldBe false
    }

    test("cancellation, failed repair, linkage and infrastructure failures cannot be reclassified as chunk data") {
        val local = ChunkDataFailure("tile write", IllegalArgumentException("shrieking"))
        for (error in listOf(CancellationException(), RejectedExecutionException(), SecurityException(),
            IllegalStateException("repair failed", local), IllegalStateException("API", LinkageError()),
            IllegalArgumentException().apply { addSuppressed(IllegalStateException()) })) {
            shouldThrow<RuntimeException> { chunkData("comparison") { throw error } } shouldBe error
        }
        shouldThrow<LinkageError> { chunkData("tile write") { throw LinkageError() } }
    }

    test("only a known local veto can defer a partial write, never a provider failure or unresolved undo error") {
        val entity = LocalProtection("protected_entity")
        canDeferPartial(entity, "protected_entity", false) shouldBe true
        canDeferPartial(TerrainConflict(), "lands_claim", false) shouldBe true
        canDeferPartial(LocalProtection("player_nearby"), "block_entity", false) shouldBe true
        canDeferPartial(entity, "protected_entity", true) shouldBe false
        canDeferPartial(IllegalStateException("protected_entity"), "protected_entity", false) shouldBe false
        canDeferPartial(IllegalStateException("write failed"), "protected_entity", false) shouldBe false
        for (denied in listOf(null, "protected_block", "protected_biome", "world_unloaded",
            "lands_unavailable", "block_protection_unavailable", "chunk_unavailable", "rollback_write_failed")) {
            canDeferPartial(entity, denied, false) shouldBe false
        }
    }

    test("two subsequent edits survive the 398-position rollback without counting as restored") {
        val conflict = TerrainConflict()
        val rollback = QueueRollback(conflict)
        val live = MutableList(398) { if (it < 2) external else generated }
        val reverted = live.indices.reversed().count { i ->
            rollback.undo(edit, { live[i] }) { live[i] = original }
        }
        reverted shouldBe 396
        live.take(2) shouldBe listOf(external, external)
        live.drop(2).all { it == original } shouldBe true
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
        rollback.undo(edit, { original }) { error("must not write") } shouldBe false
        rollback.original shouldBe 1
        rollback.changed shouldBe 0
        rollback.canSkip(conflict, 1, 0, true, false) shouldBe true
    }

    test("read failure, refused write, missing provider and failed readback all leave an unresolved position") {
        val conflict = TerrainConflict()
        val rollback = QueueRollback(conflict)
        shouldThrow<IllegalStateException> { rollback.undo(edit, { error("read") }) {} }.message shouldBe "read"
        shouldThrow<IllegalStateException> { rollback.undo(edit, { generated }) { error("protected") } }.message shouldBe "protected"
        shouldThrow<LinkageError> { rollback.undo(edit, { generated }) { throw LinkageError() } }
        shouldThrow<IllegalStateException> { rollback.undo(edit, { generated }) {} }.message shouldBe "rollback_write_failed"
        rollback.original shouldBe 0
        rollback.changed shouldBe 0
        rollback.canSkip(conflict, 4, 0, true, false) shouldBe false
    }
})
