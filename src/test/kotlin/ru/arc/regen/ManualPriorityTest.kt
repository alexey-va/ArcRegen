package ru.arc.regen

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.bukkit.configuration.file.YamlConfiguration
import ru.arc.core.LifecycleTaskScope
import ru.arc.core.ScheduledTask
import ru.arc.core.TaskScheduler
import ru.arc.paper.testing.MockBukkitTestRuntime
import java.util.BitSet
import java.util.concurrent.TimeUnit

class ManualPriorityTest : FunSpec({
    test("a manual preview reserves the next turn and can be cancelled or revoked before handoff") {
        MockBukkitTestRuntime.open().use { paper ->
            val world = paper.addSimpleWorld("vanilla")
            val source = paper.addSimpleWorld("reference")
            val plugin = paper.createSimplePlugin("TestRegen")
            val player = paper.addPlayer("Builder")
            val owner = player.uniqueId.toString()
            val permission = player.addAttachment(plugin)
            permission.setPermission(ADMIN, true)
            permission.setPermission(FORCE, true)
            val scheduled = mutableListOf<Runnable>()
            val tasks = LifecycleTaskScope(mockk<TaskScheduler> {
                every { runLater(any(), any()) } answers {
                    if (firstArg<Long>() == 1L) scheduled.add(secondArg())
                    mockk<ScheduledTask>(relaxed = true)
                }
            })
            val settings = RegenSettings.read(YamlConfiguration().apply { set("worlds", emptyList<String>()) })
            val engine = RegenEngine(plugin, tasks, settings, mockk(), mockk(), mockk()) {}
            try {
                val plan = QueuePlan(world.uid, source.uid, 1, listOf(SavedRegion(0, 0, BitSet().apply { set(0) })),
                    0, 0, 0, 1)
                val manual = Selection(world.uid, source.uid, RegenArea.radius(128, 128, 1), force = true, radius = true)
                val messages = mutableListOf<String>()
                fun request() = engine.confirmOrPreview(manual, owner, "/regen 1 --force", messages::add)
                fun background() = engine.queued(plan, 0, settings.queueSpeed(), emptySet()) {}
                background()
                engine.playerStatus(owner, "Фоновая очередь", messages::add)
                messages.single() shouldBe "Фоновая очередь"
                request()
                messages.last().contains("Запрос принят · чанков 9") shouldBe true
                shouldThrow<IllegalStateException> { request() }
                engine.cancel(owner).contains("до начала") shouldBe true
                engine.queueBusy shouldBe true
                engine.manualBusy shouldBe false
                request()
                engine.disconnect(player.uniqueId)
                engine.manualBusy shouldBe false
                engine.queueBusy shouldBe true
                request()
                engine.pauseQueue()
                engine.queueBusy shouldBe false
                engine.busy shouldBe true
                permission.setPermission(FORCE, false)
                scheduled.last().run()
                messages.last().contains("потерял доступ") shouldBe true
                engine.busy shouldBe false
                permission.setPermission(FORCE, true)
                background()
                request()
                engine.pauseQueue()
                scheduled.last().run()
                engine.playerStatus(owner, null, messages::add)
                messages.last() shouldBe "Проверка · проверено 0 из 9"
                engine.manualBusy shouldBe true
                engine.queueBusy shouldBe false
            } finally {
                engine.closeAsync().get(5, TimeUnit.SECONDS)
                tasks.close()
            }
        }
    }
})
