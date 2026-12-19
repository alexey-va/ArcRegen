package ru.arc.regen

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.bukkit.Chunk
import org.bukkit.ChunkSnapshot
import org.bukkit.World
import java.util.concurrent.CompletionException
import java.util.function.Consumer

class ReferenceReadTest : FunSpec({
    test("the reference is usable after Paper drops the temporary ticket before the next tick") {
        val source = mockk<World>()
        val snapshot = mockk<ChunkSnapshot>()
        var available = false
        val chunk = mockk<Chunk> {
            every { world } returns source
            every { x } returns -3
            every { z } returns 6
            every { isLoaded } answers { available }
            every { getTileEntities(false) } returns emptyArray()
            every { getChunkSnapshot(false, true, false) } answers { check(available); snapshot }
        }
        every { source.players } returns emptyList()
        every { source.getChunkAtAsync(-3, 6, true, any<Consumer<Chunk?>>()) } answers {
            available = true
            lastArg<Consumer<Chunk?>>().accept(chunk)
            available = false
        }
        for (force in listOf(false, true)) {
            val read = readReference(source, -3, 6, force, true) { true }
            chunk.isLoaded shouldBe false
            read.join().snapshot shouldBe snapshot
        }
        verify(exactly = 2) { chunk.getChunkSnapshot(false, true, false) }
    }

    test("a warm reference still requires live authorization and a fresh snapshot") {
        val source = mockk<World>()
        val snapshot = mockk<ChunkSnapshot>()
        val chunk = mockk<Chunk> {
            every { world } returns source
            every { x } returns 1
            every { z } returns 2
            every { isLoaded } returns true
            every { getTileEntities(false) } returns emptyArray()
            every { getChunkSnapshot(false, true, false) } returns snapshot
        }
        every { source.players } returns emptyList()
        every { source.isChunkLoaded(1, 2) } returns true
        every { source.getChunkAt(1, 2, false) } returns chunk
        readReference(source, 1, 2, false, false, true) { false }.isCancelled shouldBe true
        readReference(source, 1, 2, false, false, true) { true }.join().snapshot shouldBe snapshot
        verify(exactly = 1) { chunk.getChunkSnapshot(false, true, false) }
    }

    test("an unloaded or incorrect reference fails closed and a late callback reads nothing") {
        val source = mockk<World>()
        lateinit var onLoad: Consumer<Chunk?>
        every { source.getChunkAtAsync(0, 1, true, any<Consumer<Chunk?>>()) } answers {
            onLoad = lastArg<Consumer<Chunk?>>()
        }
        val chunk = mockk<Chunk> {
            every { world } returns source
            every { x } returns 0
            every { z } returns 1
            every { isLoaded } returns false
        }
        fun fail() {
            val read = readReference(source, 0, 1, true, false) { true }
            onLoad.accept(chunk)
            shouldThrow<CompletionException> { read.join() }.cause?.message shouldBe "reference_unavailable"
        }
        fail()
        every { chunk.isLoaded } returns true
        every { chunk.x } returns 2
        fail()
        val cancelled = readReference(source, 0, 1, true, false) { false }
        onLoad.accept(chunk)
        cancelled.isCancelled shouldBe true
        verify(exactly = 0) { chunk.getChunkSnapshot(any(), any(), any()) }
    }
})
