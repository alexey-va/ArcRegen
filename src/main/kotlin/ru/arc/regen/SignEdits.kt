package ru.arc.regen

import net.kyori.adventure.text.ComponentIteratorFlag
import net.kyori.adventure.text.ComponentIteratorType
import net.kyori.adventure.text.serializer.gson.GsonComponentSerializer
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.Material
import org.bukkit.block.Block
import org.bukkit.block.BlockFace
import org.bukkit.block.Sign
import org.bukkit.block.TileState
import org.bukkit.block.data.BlockData
import org.bukkit.block.data.type.HangingSign
import org.bukkit.block.data.type.Sign as StandingSign
import org.bukkit.block.data.type.WallHangingSign
import org.bukkit.block.data.type.WallSign
import org.bukkit.block.sign.Side
import java.security.MessageDigest

internal object SignEdits {
    // CMI's SignEdit blacklist and the elevator header configured on Survival.
    private val serviceHeaders = setOf(
        "[private]", "[more users]", "[everyone]", "[adminshop]", "[chestshop]", "[cmielevator]", "[лифт]",
    )
    private val craftBookHeaders = setOf("[bridge]", "[bridge end]", "[door]", "[door up]", "[door down]", "[gate]")

    fun isSign(material: Material): Boolean =
        material.name.endsWith("_SIGN") && !material.name.startsWith("LEGACY_")

    fun removable(state: Sign): Boolean {
        // isEditable() is !isWaxed. The editor UUID identifies a live editing session.
        if (!state.isPlaced || !isSign(state.type) || !state.persistentDataContainer.isEmpty ||
            state.allowedEditorUniqueId != null) return false

        return Side.entries.none { side ->
            val lines = state.getSide(side).lines()
            val plain = PlainTextComponentSerializer.plainText()
            plain.serialize(lines[0]).trim().lowercase() in serviceHeaders ||
                plain.serialize(lines[1]).trim().lowercase() in craftBookHeaders ||
                // QuickShop-Hikari's fallback for old wall signs without its PDC tag.
                (state.type.name.endsWith("_WALL_SIGN") &&
                    LegacyComponentSerializer.legacySection().serialize(lines[1]).startsWith("§d§o ")) ||
                lines.any { line ->
                    line.iterable(ComponentIteratorType.DEPTH_FIRST, ComponentIteratorFlag.INCLUDE_TRANSLATABLE_COMPONENT_ARGUMENTS)
                        .any { it.clickEvent() != null || it.hoverEvent() != null }
                }
        }
    }

    fun supportKeys(sign: Sign, chunkX: Int = sign.x shr 4, chunkZ: Int = sign.z shr 4): Set<Int> {
        val directions = when (val data = sign.blockData) {
            is StandingSign -> listOf(BlockFace.DOWN)
            is WallSign -> listOf(data.facing.oppositeFace)
            is HangingSign -> listOf(BlockFace.UP)
            // Either end of the bar can support a wall hanging sign.
            is WallHangingSign -> if (data.facing.modX != 0) listOf(BlockFace.NORTH, BlockFace.SOUTH)
                else listOf(BlockFace.WEST, BlockFace.EAST)
            else -> emptyList()
        }
        val x = sign.x
        val z = sign.z
        return buildSet {
            for (direction in directions) {
                val supportX = x + direction.modX
                val supportZ = z + direction.modZ
                if (supportX shr 4 == chunkX && supportZ shr 4 == chunkZ) {
                    add(tileKey(supportX, sign.y + direction.modY, supportZ))
                }
            }
        }
    }

    fun capture(block: Block): Sign {
        val snapshot = state(block, snapshot = true)
        check(removable(snapshot)) { "sign_protected" }
        return snapshot
    }

    fun fingerprint(snapshot: Sign): ByteArray {
        check(snapshot.isSnapshot) { "sign_unavailable" }
        return textFingerprint(snapshot)
    }

    fun replace(block: Block, target: BlockData, snapshot: Sign) {
        val original = snapshot.blockData
        checkSnapshot(block, original, snapshot)
        check(!isSign(target.material)) { "sign_unavailable" }
        check(block.blockData == original) { "changed_during_work" }
        val live = state(block, snapshot = false)
        check(removable(live) && textFingerprint(live).contentEquals(fingerprint(snapshot))) { "changed_during_work" }
        withRecovery(recover = { restoreOriginal(block, original, snapshot) }) { write(block, target) }
    }

    fun restore(block: Block, original: BlockData, snapshot: Sign) {
        checkSnapshot(block, original, snapshot)
        val current = block.blockData
        check(!isSign(current.material) && block.getState(false) !is TileState) { "changed_during_work" }
        withRecovery(recover = { if (block.blockData != current) write(block, current) }) {
            restoreOriginal(block, original, snapshot)
        }
    }

    private fun state(block: Block, snapshot: Boolean): Sign {
        val state = block.getState(snapshot)
        check(state is Sign && state.isPlaced && state.isSnapshot == snapshot && state.type == block.type) {
            "sign_unavailable"
        }
        return state
    }

    private fun checkSnapshot(block: Block, original: BlockData, snapshot: Sign) {
        check(isSign(original.material) && snapshot.isSnapshot && snapshot.isPlaced &&
            snapshot.block == block && snapshot.blockData == original && snapshot.persistentDataContainer.isEmpty) {
            "sign_unavailable"
        }
    }

    private fun restoreOriginal(block: Block, original: BlockData, snapshot: Sign) {
        check(snapshot.update(true, false) && block.blockData == original) { "sign_unavailable" }
        check(textFingerprint(state(block, snapshot = false)).contentEquals(fingerprint(snapshot))) { "sign_unavailable" }
    }

    private fun textFingerprint(state: Sign): ByteArray {
        val hash = MessageDigest.getInstance("SHA-256")
        hash.update(if (state.isWaxed) 1 else 0)
        for (side in Side.entries) {
            val face = state.getSide(side)
            hash.update((face.color?.ordinal ?: -1).toByte())
            hash.update(if (face.isGlowingText) 1 else 0)
            for (line in face.lines()) {
                hash.update(GsonComponentSerializer.gson().serialize(line).encodeToByteArray())
                // JSON escapes NUL even when a line contains it.
                hash.update(0)
            }
        }
        return hash.digest()
    }

    private fun write(block: Block, data: BlockData) {
        block.setBlockData(data, false)
        check(block.blockData.sameState(data)) { "sign_unavailable" }
    }

    private inline fun withRecovery(recover: () -> Unit, edit: () -> Unit) {
        try {
            edit()
        } catch (failure: Exception) {
            try {
                recover()
            } catch (recovery: Exception) {
                if (recovery !== failure) failure.addSuppressed(recovery)
            }
            throw failure
        }
    }
}
