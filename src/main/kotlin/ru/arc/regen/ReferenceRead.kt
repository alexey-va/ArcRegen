package ru.arc.regen

import org.bukkit.Chunk
import org.bukkit.ChunkSnapshot
import org.bukkit.World
import java.util.concurrent.CompletableFuture
import java.util.function.Consumer

internal data class ReferenceRead(val snapshot: ChunkSnapshot, val preserved: Set<Int>)

/**
 * Paper releases the temporary load ticket when its callback returns. The budget queue can
 * resume a tick later, so capture the immutable snapshot here, without ticking the clean world.
 */
internal fun readReference(
    world: World, x: Int, z: Int, force: Boolean, expireContainers: Boolean, current: () -> Boolean,
): CompletableFuture<ReferenceRead> {
    val result = CompletableFuture<ReferenceRead>()
    val thread = Thread.currentThread()
    world.getChunkAtAsync(x, z, true, Consumer<Chunk?> { chunk ->
        if (result.isDone) return@Consumer
        try {
            check(Thread.currentThread() === thread) { "off_thread" }
            if (!current()) {
                result.cancel(false)
                return@Consumer
            }
            check(chunk != null && chunk.world === world && chunk.x == x && chunk.z == z && chunk.isLoaded) {
                "reference_unavailable"
            }
            check(world.players.isEmpty()) { "В эталоне есть игроки" }
            val fixed = if (force) preservedTiles(chunk, expireContainers) else {
                check(!hasProtectedTiles(chunk, expireContainers)) { "reference_block_entity" }
                emptySet()
            }
            result.complete(ReferenceRead(chunk.getChunkSnapshot(false, true, false), fixed))
        } catch (failure: Throwable) {
            result.completeExceptionally(failure)
        }
    })
    return result
}
