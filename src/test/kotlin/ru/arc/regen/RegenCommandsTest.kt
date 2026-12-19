package ru.arc.regen

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.mockk.Called
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.command.BlockCommandSender
import org.bukkit.command.Command
import org.bukkit.command.CommandSender
import org.bukkit.command.ConsoleCommandSender
import org.bukkit.command.RemoteConsoleCommandSender
import org.bukkit.entity.Player
import java.util.logging.Logger

class RegenCommandsTest : FunSpec({
    val command = mockk<Command>()
    val admin = mockk<Player> {
        every { isOnline } returns true
        every { isOp } returns true
        every { hasPermission(any<String>()) } returns true
    }
    fun RegenCommands.execute(sender: CommandSender, label: String, vararg args: String): String {
        val output = mutableListOf<Component>()
        every { sender.sendMessage(capture(output)) } returns Unit
        onCommand(sender, command, label, args) shouldBe true
        return output.joinToString("\n") { PlainTextComponentSerializer.plainText().serialize(it) }
    }
    fun RegenCommands.complete(sender: CommandSender, vararg args: String) =
        onTabComplete(sender, command, "regen", args)

    test("debug denies every non-local source before touching the world, queue or settings on both labels") {
        val state = mockk<RegenActivity>()
        val route = RegenCommands("0.6.16", state, Logger.getAnonymousLogger()) { _, _, _, _ -> error("unexpected command") }
        val regular = mockk<Player> {
            every { isOnline } returns true
            every { hasPermission(ADMIN) } returns false
        }
        for (sender in listOf(admin, regular, mockk<RemoteConsoleCommandSender>(), mockk<BlockCommandSender>())) {
            for (label in listOf("regen", "arcregen", "arcregen:regen")) {
                route.execute(sender, label, "DeBuG") shouldBe "ArcRegen Нет доступа"
                route.execute(sender, label, "debug", "--force") shouldBe "ArcRegen Нет доступа"
                route.complete(sender, "deBug", "") shouldBe emptyList()
                if (sender !== admin) {
                    route.execute(sender, label, "admin") shouldBe "ArcRegen Нет доступа"
                    route.complete(sender, "ad") shouldBe emptyList()
                }
            }
        }
        verify { state wasNot Called }
    }

    test("summary respects console-only settings and the console snapshot remains available during startup") {
        val state = mockk<RegenActivity> {
            every { ready } returns false
            every { settings.consoleOnly } returns false
            every { settings.managedVanilla } returns true
            every { settings.rules } returns emptyList()
            every { settings.maxBlocks } returns 1024
            every { settings.requireLands } returns true
            every { settings.requireWorldGuard } returns false
            every { engine.debug() } returns "CoreProtect=false stage=idle historyBlocker=unavailable"
            every { engine.writeBlocker } returns HISTORY_UNAVAILABLE
            every { engine.progress() } returns "Восстановление · проверено 2 из 4"
        }
        val route = RegenCommands("1.2.3", state, Logger.getAnonymousLogger()) { _, label, _, reply -> reply(label) }
        val console = mockk<ConsoleCommandSender>()
        route.complete(console, "deb") shouldBe listOf("debug")
        route.complete(admin, "deb") shouldBe emptyList()
        route.complete(admin, "Ad") shouldBe listOf("admin")
        route.execute(console, "regen", "debug").apply {
            this shouldContain "version=1.2.3 ready=false"
            this shouldContain "tracked=unavailable"
            this shouldContain "queue=unavailable"
            this shouldContain "historyBlocker=unavailable"
        }
        route.execute(admin, "regen", "ADMIN") shouldContain "Идёт загрузка"
        every { state.ready } returns true
        every { state.tracked } returns 72
        every { state.worldQueue.debug() } returns "queue=running remaining=1/10"
        every { state.worldQueue.summary() } returns null
        route.execute(console, "arcregen", "DeBuG").apply {
            this shouldContain "tracked=72"
            this shouldContain "maxBlocks=1024"
            this shouldContain "запись доступна=false"
            this shouldContain "queue=running remaining=1/10"
        }
        route.execute(admin, "arcregen", "admin").apply {
            this shouldContain "Запись истории отключена"
            this shouldContain "проверено 2 из 4"
            this shouldContain "/arcregen status"
            this shouldNotContain "queue"
            this shouldNotContain "debug"
        }
        every { state.settings.consoleOnly } returns true
        route.execute(admin, "regen", "admin") shouldContain "Нет доступа"
        route.complete(admin, "ad") shouldBe emptyList()
        route.execute(console, "regen", "admin") shouldContain "/arcregen queue status"
        route.execute(admin, "regen", "status") shouldBe "ArcRegen regen"
    }
})
