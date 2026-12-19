package ru.arc.regen

import org.bukkit.Chunk
import org.bukkit.ChunkSnapshot
import org.bukkit.Material
import org.bukkit.World
import org.bukkit.block.TileState
import java.util.concurrent.CompletableFuture
import java.util.function.Consumer

internal data class ReferenceRead(val snapshot: ChunkSnapshot, val preserved: Set<Int>)

/**
 * Paper releases the temporary load ticket when its callback returns. The budget queue can
 * resume a tick later, so capture the immutable snapshot here, without ticking the clean world.
 */
internal fun readReference(
    world: World, x: Int, z: Int, force: Boolean, expireContainers: Boolean,
    useLoaded: Boolean = false, claimsOnly: Boolean = false, current: () -> Boolean,
): CompletableFuture<ReferenceRead> =
    captureReference(world, x, z, true, useLoaded, current) { chunk ->
        val fixed = when {
            claimsOnly -> emptySet()
            force -> preservedTiles(chunk, expireContainers)
            else -> {
                check(!hasProtectedTiles(chunk, expireContainers)) { "reference_block_entity" }
                emptySet()
            }
        }
        ReferenceRead(chunkData("reference snapshot") { chunk.getChunkSnapshot(false, true, false) }, fixed)
    }

// getTileEntities() misses pending tiles. Only the changed positions from the
// snapshot need a second visit, with generation disabled and no ticking ticket.
internal fun readReferenceTiles(
    world: World, x: Int, z: Int, diff: TerrainDiff, types: Set<Material>, current: () -> Boolean,
): CompletableFuture<Map<Int, TileState>> =
    captureReference(world, x, z, false, true, current) { chunk ->
        buildMap {
            for ((i, change) in diff.containers.withIndex()) {
                if (change.after.material !in types) continue
                val state = chunkData("reference tile") { chunk.getBlock(change.x, change.y, change.z).getState(true) }
                check(state is TileState && state.isSnapshot && state.blockData == change.after) { "reference_block_entity" }
                put(diff.containerStart + i, state)
            }
        }
    }

private fun <T> captureReference(
    world: World, x: Int, z: Int, generate: Boolean, useLoaded: Boolean, current: () -> Boolean, read: (Chunk) -> T,
): CompletableFuture<T> {
    val result = CompletableFuture<T>()
    val thread = Thread.currentThread()
    val capture = Consumer<Chunk?> { chunk ->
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
            result.complete(read(chunk))
        } catch (failure: Throwable) {
            result.completeExceptionally(failure)
        }
    }
    if (useLoaded && world.isChunkLoaded(x, z)) capture.accept(world.getChunkAt(x, z, false))
    else world.getChunkAtAsync(x, z, generate, capture)
    return result
}
