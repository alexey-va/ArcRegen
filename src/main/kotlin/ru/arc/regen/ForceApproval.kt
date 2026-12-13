package ru.arc.regen

import org.bukkit.Chunk
import org.bukkit.block.Container
import org.bukkit.block.Sign
import org.bukkit.block.data.BlockData
import java.security.MessageDigest
import java.util.HexFormat

/**
 * The short force prompt authorizes a square of terrain, but not a changed inventory or
 * sign. Read only the current world's editable tiles. Keep one digest per approved chunk,
 * never its snapshots. Each step reads at most one inventory on the server thread.
 */
internal class ForceApproval(chunk: Chunk, expireContainers: Boolean, preserved: Set<Int>) {
    private val keys = chunk.getTileEntities(false).mapNotNull { state ->
        val key = tileKey(state.x, state.y, state.z)
        if (key !in preserved && (state is Sign ||
                expireContainers && state is Container && ContainerEdits.isContainer(state.type))) key else null
    }.sorted()
    private val entries = mutableMapOf<Int, ByteArray>()
    private val digest = MessageDigest.getInstance("SHA-256")
    private var next = 0

    fun step(chunk: Chunk): String? {
        if (next < keys.size) {
            val key = keys[next++]
            val block = chunk.getBlock(key shr 4 and 15, key shr 8, key and 15)
            val data = block.blockData
            val contents = if (SignEdits.isSign(data.material)) SignEdits.fingerprint(SignEdits.capture(block))
                else ContainerEdits.fingerprint(checkNotNull(ContainerEdits.capture(block)) { "containers_changed" })
            val hash = entry(key, data, contents)
            entries[key] = hash
            digest.update(hash)
            if (next < keys.size) return null
        }
        return HexFormat.of().formatHex(digest.digest())
    }

    // A tile could change while a reference is being generated or a snapshot compared.
    fun matches(key: Int, data: BlockData, contents: ByteArray): Boolean =
        entries[key]?.contentEquals(entry(key, data, contents)) == true

    private fun entry(key: Int, data: BlockData, contents: ByteArray) =
        MessageDigest.getInstance("SHA-256").run {
            update("$key ${data.asString}\n".encodeToByteArray())
            digest(contents)
        }
}
