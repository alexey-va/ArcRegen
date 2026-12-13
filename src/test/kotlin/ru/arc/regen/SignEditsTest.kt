package ru.arc.regen

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.event.ClickEvent
import net.kyori.adventure.text.event.HoverEvent
import net.kyori.adventure.text.format.NamedTextColor
import net.kyori.adventure.text.format.TextDecoration
import org.bukkit.DyeColor
import org.bukkit.Material
import org.bukkit.block.Block
import org.bukkit.block.BlockFace
import org.bukkit.block.BlockState
import org.bukkit.block.Sign
import org.bukkit.block.data.BlockData
import org.bukkit.block.data.type.HangingSign
import org.bukkit.block.data.type.Sign as StandingSign
import org.bukkit.block.data.type.WallHangingSign
import org.bukkit.block.data.type.WallSign
import org.bukkit.block.sign.Side
import org.bukkit.block.sign.SignSide
import java.util.UUID

class SignEditsTest : FunSpec({
    test("recognizes standing, wall and both hanging sign materials") {
        listOf(Material.OAK_SIGN, Material.CHERRY_WALL_SIGN, Material.PALE_OAK_HANGING_SIGN, Material.BAMBOO_WALL_HANGING_SIGN)
            .all(SignEdits::isSign) shouldBe true
        SignEdits.isSign(Material.OAK_PLANKS) shouldBe false
        SignEdits.isSign(Material.AIR) shouldBe false
    }

    test("ordinary text, formatting and wax leave signs removable once the editor closes") {
        val back = face(Component.text("[Маяк]", NamedTextColor.YELLOW, TextDecoration.BOLD), Component.text("Мой дом"))
        val sign = sign(back = back)
        SignEdits.removable(sign) shouldBe true
        every { sign.isWaxed } returns true
        SignEdits.removable(sign) shouldBe true
        every { sign.allowedEditorUniqueId } returns UUID(0, 1)
        SignEdits.removable(sign) shouldBe false
        every { sign.allowedEditorUniqueId } returns null
        SignEdits.removable(sign) shouldBe true
    }

    test("persistent data and known service headers protect either sign face") {
        val tagged = sign()
        every { tagged.persistentDataContainer.isEmpty } returns false
        SignEdits.removable(tagged) shouldBe false

        SignEdits.removable(sign(front = face(Component.text("[Private]")))) shouldBe false
        SignEdits.removable(sign(back = face(Component.text("[лИфт]", NamedTextColor.GREEN)))) shouldBe false
        SignEdits.removable(sign(front = face(Component.text("Про текст"), Component.text("[Private]")))) shouldBe true
    }

    test("legacy QuickShop wall signs retain their documented second line marker") {
        val text = face(Component.text("Витрина"), Component.text(" старая", NamedTextColor.LIGHT_PURPLE, TextDecoration.ITALIC))
        SignEdits.removable(sign(type = Material.DARK_OAK_WALL_SIGN, front = text)) shouldBe false
        SignEdits.removable(sign(type = Material.DARK_OAK_SIGN, front = text)) shouldBe true
    }

    test("CraftBook mechanics protect a sign when their label is on the second line") {
        for (marker in listOf("[Bridge]", "[Bridge End]", "[Door]", "[Door Up]", "[Door Down]", "[Gate]")) {
            val label = Component.text(marker, NamedTextColor.YELLOW)
            val mechanic = face(Component.empty(), label)
            SignEdits.removable(sign(front = mechanic)) shouldBe false
            SignEdits.removable(sign(back = mechanic)) shouldBe false
            SignEdits.removable(sign(front = face(label))) shouldBe true
        }
    }

    test("protects support according to orientation without wrapping across a chunk edge") {
        fun keys(data: BlockData, x: Int = 4, z: Int = 7) = SignEdits.supportKeys(mockk {
            every { blockData } returns data
            every { this@mockk.x } returns x
            every { this@mockk.z } returns z
            every { y } returns 64
        })

        keys(mockk<StandingSign>()) shouldBe setOf(tileKey(4, 63, 7))
        keys(mockk<HangingSign>()) shouldBe setOf(tileKey(4, 65, 7))
        keys(mockk<WallSign> { every { facing } returns BlockFace.EAST }, x = -1) shouldBe setOf(tileKey(-2, 64, 7))
        keys(mockk<WallSign> { every { facing } returns BlockFace.WEST }, x = -1) shouldBe emptySet<Int>()
        keys(mockk<WallHangingSign> { every { facing } returns BlockFace.NORTH }) shouldBe
            setOf(tileKey(3, 64, 7), tileKey(5, 64, 7))
        keys(mockk<WallHangingSign> { every { facing } returns BlockFace.NORTH }, x = 15) shouldBe setOf(tileKey(14, 64, 7))
        keys(mockk<WallHangingSign> { every { facing } returns BlockFace.EAST }, z = 0) shouldBe setOf(tileKey(4, 64, 1))
    }

    test("a nested click or hover on either side keeps the sign") {
        val nestedClick = Component.text("Клик").append(Component.text("сюда").clickEvent(ClickEvent.suggestCommand("/spawn")))
        SignEdits.removable(sign(back = face(nestedClick))) shouldBe false
        val hover = Component.text("Подсказка").hoverEvent(HoverEvent.showText(Component.text("Текст")))
        SignEdits.removable(sign(front = face(hover))) shouldBe false
    }

    test("fingerprints cover order, rich text, side colors, glow and wax") {
        val front = Component.text("Первый")
        val back = Component.text("Второй")
        val original = SignEdits.fingerprint(sign(front = face(front), back = face(back)))
        SignEdits.fingerprint(sign(front = face(front), back = face(back))).contentEquals(original) shouldBe true
        listOf(
            sign(front = face(back), back = face(front)),
            sign(front = face(front.color(NamedTextColor.BLUE)), back = face(back)),
            sign(front = face(front), back = face(Component.empty(), back)),
            sign(front = face(front, color = DyeColor.BLUE), back = face(back)),
            sign(front = face(front), back = face(back, color = DyeColor.BLUE)),
            sign(front = face(front, glow = true), back = face(back)),
            sign(front = face(front), back = face(back, glow = true)),
            sign(front = face(front), back = face(back), waxed = true),
        ).forEach { SignEdits.fingerprint(it).contentEquals(original) shouldBe false }
    }

    test("captures a detached sign, replaces without physics and restores the original snapshot") {
        val edit = SignFixture()
        val snapshot = SignEdits.capture(edit.block)
        snapshot shouldBe edit.snapshot

        SignEdits.replace(edit.block, edit.target, snapshot)
        edit.block.blockData shouldBe edit.target
        SignEdits.restore(edit.block, edit.original, snapshot)
        edit.block.blockData shouldBe edit.original
        verify(exactly = 1) { edit.block.setBlockData(edit.target, false) }
        verify(exactly = 1) { snapshot.update(true, false) }
    }

    test("rejects a live state as a snapshot and a sign whose text changed after capture") {
        val edit = SignFixture()
        val snapshot = SignEdits.capture(edit.block)
        every { edit.live.getSide(Side.BACK) } returns face(Component.text("Изменено"))
        shouldThrow<IllegalStateException> {
            SignEdits.replace(edit.block, edit.target, snapshot)
        }.message shouldBe "changed_during_work"
        every { edit.block.getState(true) } returns edit.live
        shouldThrow<IllegalStateException> { SignEdits.capture(edit.block) }.message shouldBe "sign_unavailable"
        verify(exactly = 0) { edit.block.setBlockData(any(), any()) }
    }

    test("failure after replacement recreates the captured sign immediately") {
        val edit = SignFixture().apply { failReplace = true }
        val snapshot = SignEdits.capture(edit.block)
        shouldThrow<IllegalStateException> {
            SignEdits.replace(edit.block, edit.target, snapshot)
        }.message shouldBe "failed target placement"
        edit.block.blockData shouldBe edit.original
        verify(exactly = 1) { snapshot.update(true, false) }
    }

    test("failed sign restoration returns the block to the replacement data") {
        val edit = SignFixture()
        val snapshot = SignEdits.capture(edit.block)
        SignEdits.replace(edit.block, edit.target, snapshot)
        edit.failRestore = true
        shouldThrow<IllegalStateException> {
            SignEdits.restore(edit.block, edit.original, snapshot)
        }.message shouldBe "sign_unavailable"
        edit.block.blockData shouldBe edit.target
    }
})

private class SignFixture {
    private val type = Material.CRIMSON_WALL_HANGING_SIGN
    val original = mockk<BlockData> { every { material } returns type }
    val target = mockk<BlockData> { every { material } returns Material.AIR }
    var failReplace = false
    var failRestore = false
    private var current = original
    private val front = face(Component.text("Вход"))
    private val back = face(Component.text("Выход"), color = DyeColor.PINK, glow = true)
    val snapshot = sign(type = type, front = front, back = back, waxed = true)
    val live = sign(type = type, front = front, back = back, waxed = true, detached = false)
    private val ordinary = mockk<BlockState>()
    val block = mockk<Block> {
        every { type } answers { current.material }
        every { blockData } answers { current }
        every { getState(any()) } answers {
            if (current !== original) ordinary else if (firstArg<Boolean>()) snapshot else live
        }
        every { setBlockData(any(), false) } answers {
            current = firstArg<BlockData>()
            if (failReplace) error("failed target placement")
        }
    }

    init {
        every { snapshot.block } returns block
        every { snapshot.blockData } returns original
        every { snapshot.update(true, false) } answers {
            current = original
            !failRestore
        }
    }
}

private fun sign(
    type: Material = Material.OAK_SIGN,
    front: SignSide = face(),
    back: SignSide = face(),
    waxed: Boolean = false,
    detached: Boolean = true,
): Sign = mockk {
    every { this@mockk.type } returns type
    every { isPlaced } returns true
    every { isSnapshot } returns detached
    every { isWaxed } returns waxed
    every { allowedEditorUniqueId } returns null
    every { persistentDataContainer } returns mockk { every { isEmpty } returns true }
    every { getSide(Side.FRONT) } returns front
    every { getSide(Side.BACK) } returns back
}

private fun face(vararg components: Component, color: DyeColor = DyeColor.BLACK, glow: Boolean = false): SignSide = mockk {
    every { lines() } returns components.toList() + List(4 - components.size) { Component.empty() }
    every { this@mockk.color } returns color
    every { isGlowingText } returns glow
}
