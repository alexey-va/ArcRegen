package ru.arc.regen

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.bukkit.configuration.file.YamlConfiguration
import org.bukkit.entity.EntityType
import org.bukkit.plugin.java.JavaPlugin
import ru.arc.core.LifecycleTaskScope
import ru.arc.core.ScheduledTask
import ru.arc.core.TaskScheduler
import ru.arc.paper.testing.MockBukkitTestRuntime
import java.nio.file.Files
import java.util.BitSet
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit.SECONDS
import java.util.logging.Level
import java.util.logging.Logger
import kotlin.io.path.createTempDirectory

class WorldQueueTest : FunSpec({
    test("a queue filled with ArcCivs cannot resume without it and keeps its original bytes") {
        withQueue {
            val policy = settings.copy(blockProviders = setOf("ArcCivs"))
            val old = legacy.advance(0, QueueResult.DEFERRED).copy(guardKey = queueGuardKey(policy, false, false, "1.21.11"))
            store.write(old)
            val bytes = Files.readAllBytes(store.path)
            session {
                holdsAutomatic shouldBe true
                status().contains("queue rebuild") shouldBe true
                shouldThrow<IllegalStateException> { resume() }
                tick()
                issued.isEmpty() shouldBe true
            }
            Files.readAllBytes(store.path).contentEquals(bytes) shouldBe true
            every { engine.blockProviders.names() } returns setOf("ArcCivs")
            session {
                status().contains("queue rebuild") shouldBe false
                issued.isEmpty() shouldBe true
            }
        }
    }

    test("claims-only processes the full saved mask and retries an occupied chunk on 26.3 and custom builds") {
        for (version in listOf("26.3", "custom-paper")) withQueue {
            every { plugin.server.minecraftVersion } returns version
            val fresh = legacy.copy(guardKey = queueGuardKey(settings, false, false, version))
            val args = listOf("queue", "resume", "vanilla", fresh.id)
            store.write(fresh)
            session {
                shouldThrow<IllegalArgumentException> { command(args.dropLast(1) + "other", onlyClaims = true) {} }
                shouldThrow<IllegalArgumentException> { command(args, setOf(EntityType.PIG), true) {} }
                command(args, onlyClaims = true) {}
                flush()
                saved().running shouldBe true
                tick()
                complete(QueueResult.WAIT_FOR_PLAYER)
                flush()
                saved().deferred[0] shouldBe true
                saved().next() shouldBe 1
                tick()
                complete(QueueResult.CHANGED)
                pause()
                flush()
                saved().next() shouldBe 2
            }
            session {
                tick()
                issued shouldBe listOf(0, 1)
                command(args, onlyClaims = true) {}
                flush()
                tick()
                complete(QueueResult.UNCHANGED)
                tick()
                complete(QueueResult.CHANGED)
                flush()
                saved().remaining shouldBe 0
                saved().changed shouldBe 2
                saved().unchanged shouldBe 1
                saved().skipped shouldBe 0
            }
            issued shouldBe listOf(0, 1, 2, 0)
            claimsOnlyRuns shouldBe listOf(true, true, true, true)
        }
    }

    test("missing tile support blocks claims-only before starting or changing the saved plan") {
        withQueue {
            every { plugin.server.minecraftVersion } returns "26.3"
            every { engine.requireClaimsOnlySupport() } throws IllegalStateException("missing snapshot API")
            val plan = legacy.advance(0, QueueResult.DEFERRED).advance(1, QueueResult.CHANGED)
                .advance(2, QueueResult.CHANGED).copy(guardKey = queueGuardKey(settings, false, false, "26.3"))
            store.write(plan)
            val bytes = Files.readAllBytes(store.path)
            session {
                shouldThrow<IllegalStateException> {
                    command(listOf("queue", "resume", "vanilla", plan.id), onlyClaims = true) {}
                }.message shouldBe "missing snapshot API"
                tick()
                issued shouldBe emptyList()
            }
            Files.readAllBytes(store.path).contentEquals(bytes) shouldBe true
        }
    }

    test("claims-only continues at the saved retry after restart and stops after exhausting the mask") {
        withQueue {
            val args = listOf("queue", "resume", "vanilla", legacy.id)
            val partial = legacy.advance(0, QueueResult.DEFERRED).advance(1, QueueResult.CHANGED)
            val last = partial.advance(2, QueueResult.DEFERRED).advance(0, QueueResult.SKIPPED)
                .advance(2, QueueResult.SKIPPED)
            store.write(last)
            session {
                shouldThrow<IllegalArgumentException> { command(args.dropLast(1) + "other", onlyClaims = true) {} }
                shouldThrow<IllegalArgumentException> { command(args, setOf(EntityType.PIG), true) {} }
                command(args, onlyClaims = true) {}
                flush()
                status().contains(CLAIMS_ONLY) shouldBe true
                saved().running shouldBe true
                tick()
                complete(QueueResult.WAIT_FOR_PLAYER)
                status().contains("выхода игрока") shouldBe true
                saved().next() shouldBe 0
                tick()
                complete(QueueResult.CHANGED)
                flush()
                pause()
                flush()
                status().contains(CLAIMS_ONLY) shouldBe false
                command(args, onlyClaims = true) {}
                flush()
            }
            session {
                status().contains(CLAIMS_ONLY) shouldBe true
                saved().running shouldBe true
                issued shouldBe listOf(0, 0)
                tick()
                complete(QueueResult.DEFERRED)
                flush()
                saved().remaining shouldBe 1
                saved().running shouldBe false
            }
            session {
                tick()
                issued shouldBe listOf(0, 0, 2)
                command(args, onlyClaims = true) {}
                flush()
                tick()
                complete(QueueResult.CHANGED)
                flush()
                status().contains(CLAIMS_ONLY) shouldBe false
            }
            issued shouldBe listOf(0, 0, 2, 2)
            claimsOnlyRuns shouldBe listOf(true, true, true, true)
            saved().remaining shouldBe 0
        }
    }

    test("a confirmed claims-only pass survives two clean restarts even with an older history gap") {
        withQueue {
            store.write(legacy)
            session(clean = false) {}
            session {
                shouldThrow<IllegalStateException> { resume() }
                resumeClaims()
                flush()
                tick()
                complete(QueueResult.CHANGED)
            }
            session {
                debug().contains("claimsOnly=true") shouldBe true
                every { engine.writeBlocker } returns HISTORY_BUSY
                tick()
                issued shouldBe listOf(0)
                every { engine.writeBlocker } returns null
                tick()
                complete(QueueResult.UNCHANGED)
            }
            session {
                status().contains(CLAIMS_ONLY) shouldBe true
                tick()
                complete(QueueResult.CHANGED)
                flush()
            }
            session { tick() }
            issued shouldBe listOf(0, 1, 2)
            claimsOnlyRuns shouldBe listOf(true, true, true)
            saved().running shouldBe false
            saved().remaining shouldBe 0
        }
    }

    test("claims-only requires both a clean ledger for this world and the same working protections on restart") {
        withQueue {
            val running = legacy.copy(mode = QueueMode.CLAIMS_ONLY)
            fun refused(reason: String) {
                session {
                    status().contains(reason) shouldBe true
                    tick()
                }
                saved() shouldBe legacy
                issued shouldBe emptyList()
            }
            store.write(running)
            refused("штатной остановки") // No ledger at all.
            store.write(running)
            session(clean = false) { status().contains(CLAIMS_ONLY) shouldBe true }
            refused("штатной остановки")
            store.write(running)
            every { engine.blockProviders.names() } returns setOf("ArcCivs")
            refused("queue rebuild")
            every { engine.blockProviders.names() } returns emptySet()
            store.write(running)
            every { engine.requireClaimsOnlySupport() } throws IllegalStateException("missing snapshot API")
            refused("missing snapshot API")
            session { tick() }
            issued shouldBe emptyList()
        }
    }

    test("a paused or halted claims-only job cannot revive on restart, even after a late success") {
        withQueue {
            store.write(legacy)
            session {
                resumeClaims()
                pause()
            }
            saved() shouldBe legacy
            session {
                tick()
                resumeClaims()
                flush()
                tick()
                pause()
                complete(QueueResult.CHANGED)
            }
            saved() shouldBe legacy.advance(0, QueueResult.CHANGED)
            session {
                tick()
                resumeClaims()
                flush()
                tick()
                complete(QueueResult.HALT)
            }
            session { tick() }
            saved() shouldBe legacy.advance(0, QueueResult.CHANGED)
            issued shouldBe listOf(0, 1)
            claimsOnlyRuns shouldBe listOf(true, true)
        }
    }

    test("shutdown during a queue rollback revokes resume before the HALT callback") {
        for (rollingBack in listOf(false, true)) withQueue {
            store.write(legacy)
            session {
                resumeClaims()
                flush()
                tick()
                every { engine.queueStopPending } returns rollingBack
                // The native writer has not delivered a result when the server stops.
            }
            saved().running shouldBe !rollingBack
            saved().next() shouldBe 0
            every { engine.queueStopPending } returns false
            session { tick() }
            issued shouldBe if (rollingBack) listOf(0) else listOf(0, 0)
        }
    }

    test("only the confirmed run gets the selected entity exceptions, including its retry") {
        withQueue {
            val types = setOf(EntityType.PIG, EntityType.CHEST_MINECART)
            val pending = legacy.advance(0, QueueResult.DEFERRED).advance(1, QueueResult.CHANGED)
            store.write(pending)
            session {
                val args = listOf("queue", "resume", "vanilla", legacy.id)
                shouldThrow<IllegalArgumentException> { command(args.dropLast(1) + "other", types) {} }
                status().contains("--allow") shouldBe false
                command(args, types) {}
                flush()
                status().contains("--allow-pigs --allow-chest-minecarts") shouldBe true
                tick()
                complete(QueueResult.CHANGED)
                tick()
                complete(QueueResult.DEFERRED)
                flush()
                status().contains("--allow") shouldBe false
                resume()
                flush()
                tick()
                complete(QueueResult.DEFERRED)
                flush()
                command(args, types) {}
                flush()
            }
            session {
                status().contains("--allow") shouldBe false
                tick()
                complete(QueueResult.CHANGED)
            }
            issued shouldBe listOf(2, 0, 0, 0)
            exceptions shouldBe listOf(types, types, emptySet(), emptySet())
            saved().remaining shouldBe 0
        }
    }

    test("reload takes effect at the next admission without restarting the current job or changing a pause") {
        withQueue {
            store.write(legacy.copy(mode = QueueMode.NORMAL))
            session(adaptive = true) {
                val config = root.resolve("config.yml")
                val binding = "managed-vanilla: true\nworlds: [{target: vanilla, reference: reference, inactivity-hours: 720}]\n"
                fun reload(values: String): String {
                    Files.writeString(config, binding + values)
                    val replies = mutableListOf<String>()
                    reloadSpeed(settings, replies::add)
                    flush()
                    return replies.single()
                }
                repeat(40) { poll() }
                issued shouldBe listOf(0)
                budgets shouldBe listOf(10_000_000L)
                every { engine.busy } returns true
                reload("queue-interval-ticks: 20\nqueue-tick-budget-ms: 3").contains("фиксированный") shouldBe true
                for (bad in listOf("queue-tick-budget-ms: 0", "claim-radius: 0", "adaptive-queue: [")) {
                    reload(bad).startsWith("Скорость не изменена") shouldBe true
                    status().contains("бюджет=3 мс") shouldBe true
                }
                repeat(20) { poll() }
                issued shouldBe listOf(0)
                complete(QueueResult.CHANGED)
                every { engine.busy } returns false
                repeat(19) { poll() }
                issued shouldBe listOf(0)
                poll()
                issued shouldBe listOf(0, 1)
                budgets shouldBe listOf(10_000_000L, 3_000_000L)
                complete(QueueResult.UNCHANGED)
                pause()
                flush()
                val paused = saved()
                reload("adaptive-queue: true\nqueue-prefetch: 8").contains("предзагрузка=8") shouldBe true
                repeat(520) { poll() }
                saved() shouldBe paused
                paused.running shouldBe false
                paused.id shouldBe legacy.id
                paused.next() shouldBe 2
                resume()
                flush()
                repeat(40) { poll() }
                issued shouldBe listOf(0, 1, 2)
                budgets.last() shouldBe 10_000_000L
                complete(QueueResult.CHANGED)
            }
        }
    }

    test("CoreProtect pressure waits without advancing or losing the confirmed queue") {
        withQueue {
            store.write(legacy.copy(mode = QueueMode.NORMAL))
            session {
                every { engine.writeBlocker } returns HISTORY_BUSY
                repeat(5) { tick() }
                status().contains("ожидание CoreProtect") shouldBe true
                issued shouldBe emptyList()
                saved().running shouldBe true
                every { engine.writeBlocker } returns null
                tick()
                issued shouldBe listOf(0)
                complete(QueueResult.CHANGED)
            }
        }
    }

    test("adaptive jobs respect the busy engine, checkpoint and manual pause without changing a saved pass") {
        withQueue {
            store.write(legacy.copy(mode = QueueMode.NORMAL))
            session(adaptive = true) {
                pollTicks shouldBe 1L
                every { engine.busy } returns true
                repeat(500) { tick() }
                status().contains("темп=×40") shouldBe true
                issued shouldBe emptyList()
                every { engine.busy } returns false
                tick()
                complete(QueueResult.DEFERRED)
                repeat(8) { tick() }
                issued shouldBe listOf(0)
                flush()
                tick()
                complete(QueueResult.CHANGED)
                pause()
                flush()
                repeat(80) { tick() }
                issued shouldBe listOf(0, 1)
                saved().running shouldBe false
                saved().deferred[0] shouldBe true
                resume()
                flush()
                repeat(7) { tick() }
                status().contains("темп=×1") shouldBe true
                issued shouldBe listOf(0, 1)
                every { plugin.server.averageTickTime } returns 66.0
                tick()
                status().contains("ожидание снижения нагрузки") shouldBe true
                issued shouldBe listOf(0, 1)
                every { plugin.server.averageTickTime } returns 12.0
                repeat(40) { tick() }
                issued shouldBe listOf(0, 1, 2)
                complete(QueueResult.CHANGED)
            }
        }
    }

    test("a job completed inside the adaptive poll can pause or checkpoint before the next admission") {
        for (result in listOf(QueueResult.HALT, QueueResult.DEFERRED, QueueResult.CHANGED)) {
            withQueue {
                store.write(legacy.copy(mode = QueueMode.NORMAL))
                session(adaptive = true) {
                    every { engine.busy } returns true
                    repeat(500) { tick() }
                    every { engine.busy } returns false
                    tick()
                    issued shouldBe listOf(0)
                    every { engine.queueBusy } returns true
                    every { engine.pumpQueue() } answers {
                        every { engine.queueBusy } returns false
                        complete(result)
                    }
                    tick()
                    if (result == QueueResult.CHANGED) {
                        issued shouldBe listOf(0, 1)
                        complete(QueueResult.CHANGED)
                    } else {
                        issued shouldBe listOf(0)
                        flush()
                        saved().running shouldBe (result != QueueResult.HALT)
                        saved().deferred[0] shouldBe (result == QueueResult.DEFERRED)
                        tick()
                        if (result == QueueResult.HALT) issued shouldBe listOf(0)
                        else {
                            issued shouldBe listOf(0, 1)
                            complete(QueueResult.CHANGED)
                        }
                    }
                }
            }
        }
    }

    test("only a confirmed legacy pass restarts, saving its cursor across two clean stops and a manual pause") {
        withQueue {
            store.write(legacy)
            session {
                tick()
                command(listOf("queue", "resume", "vanilla")) {}
                shouldThrow<IllegalArgumentException> { command(listOf("queue", "resume", "vanilla", "wrong")) {} }
                tick()
                val replies = mutableListOf<String>()
                command(listOf("queue", "resume", "vanilla", legacy.id)) { replies.add(it) }
                tick()
                issued shouldBe emptyList()
                replies.single().contains("сохранено=false") shouldBe true
                flush()
                replies.last().contains("в работе") shouldBe true
                replies.last().contains("сохранено=true") shouldBe true
                saved().running shouldBe true
                tick()
                complete(QueueResult.CHANGED)
            }
            saved() shouldBe legacy.advance(0, QueueResult.CHANGED).copy(mode = QueueMode.NORMAL)
            session {
                tick()
                complete(QueueResult.UNCHANGED)
            }
            session {
                status().contains("в работе") shouldBe true
                pause()
                flush()
                status().contains("сохранено=true") shouldBe true
                saved().running shouldBe false
            }
            session { tick() }
            issued shouldBe listOf(0, 1)
            saved().next() shouldBe 2
        }
    }

    test("a legacy deferred queue stays paused and a bounded retry does not repeat after restart") {
        withQueue {
            val deferred = legacy.advance(0, QueueResult.DEFERRED).advance(1, QueueResult.DEFERRED)
            store.write(deferred)
            session {
                tick()
                issued shouldBe emptyList()
                resume()
                flush()
                tick()
                complete(QueueResult.CHANGED)
                tick()
                complete(QueueResult.DEFERRED)
                flush()
            }
            saved().retryFrom shouldBe 1
            saved().running shouldBe true
            session {
                tick()
                complete(QueueResult.CHANGED)
            }
            saved().remaining shouldBe 1
            saved().running shouldBe false
            saved().next() shouldBe null
            session {
                tick()
                issued shouldBe listOf(2, 0, 1)
                resume()
                flush()
                tick()
                complete(QueueResult.CHANGED)
            }
            session {
                tick()
                holdsAutomatic shouldBe false
            }
            issued shouldBe listOf(2, 0, 1, 0)
            saved().remaining shouldBe 0
            saved().running shouldBe false
        }
    }

    test("pause wins over an unacknowledged resume with or without a shutdown before either callback") {
        withQueue {
            store.write(legacy)
            for (acknowledge in listOf(true, false)) {
                session {
                    resume()
                    pause()
                    tick()
                    if (acknowledge) {
                        flush()
                        tick()
                        flush()
                        saved() shouldBe legacy
                    }
                }
                saved() shouldBe legacy
                session { tick() }
            }
            issued shouldBe emptyList()
        }
    }

    test("a late job completion cannot restore permission after a pause or supersede the newer cursor") {
        withQueue {
            store.write(legacy.copy(mode = QueueMode.NORMAL))
            session {
                tick()
                pause()
                complete(QueueResult.CHANGED)
                flush()
                flush()
                tick()
                saved() shouldBe legacy.advance(0, QueueResult.CHANGED)
            }
            session { tick() }
            issued shouldBe listOf(0)
        }
    }

    test("an interrupted first position stays recoverable and a halt is a persistent pause") {
        withQueue {
            store.write(legacy.copy(mode = QueueMode.NORMAL))
            session { tick() }
            session {
                tick()
                complete(QueueResult.SKIPPED)
                flush()
                saved().deferred[0] shouldBe true
                tick()
                complete(QueueResult.HALT)
            }
            session { tick() }
            saved().running shouldBe false
            saved().next() shouldBe 1
            issued shouldBe listOf(0, 0, 1)
        }
    }

    test("stop during pause preserves the unconfirmed position even before the first result or with prior deferrals") {
        withQueue {
            for (p in listOf(legacy, legacy.advance(0, QueueResult.DEFERRED).advance(1, QueueResult.UNCHANGED))) {
                val index = checkNotNull(p.next())
                store.write(p.copy(mode = QueueMode.NORMAL))
                session {
                    tick()
                    pause()
                    // Shutdown before the interrupted job can report a result.
                }
                saved() shouldBe p
                session {
                    tick()
                    issued.last() shouldBe index
                    resume()
                    flush()
                    tick()
                    complete(QueueResult.SKIPPED)
                }
                saved() shouldBe p.advance(index, QueueResult.DEFERRED).copy(mode = QueueMode.NORMAL)
            }
            issued shouldBe listOf(0, 0, 2, 2)
        }
    }

    test("a halt mid-pass protects only the interrupted position on resume without a restart") {
        withQueue {
            store.write(legacy.copy(mode = QueueMode.NORMAL))
            session {
                tick()
                complete(QueueResult.CHANGED)
                tick()
                complete(QueueResult.HALT)
                flush()
                resume()
                flush()
                tick()
                complete(QueueResult.SKIPPED)
                status().contains("отложено=1") shouldBe true
                flush()
                tick()
                complete(QueueResult.SKIPPED)
            }
            saved().deferred shouldBe BitSet().apply { set(1) }
            saved().skipped shouldBe 1
            issued shouldBe listOf(0, 1, 1, 2)
        }
    }

    test("a changed version, world, reference or protection cannot resume a running file") {
        withQueue {
            for (incompatible in listOf(
                legacy.copy(guardKey = queueGuardKey(settings, false, false, "26.3")),
                legacy.copy(target = UUID.randomUUID()), legacy.copy(reference = UUID.randomUUID()),
                legacy.copy(guardKey = queueGuardKey(settings, true, false, "1.21.11")),
            )) {
                store.write(incompatible.copy(mode = QueueMode.NORMAL))
                session {
                    status().contains("queue rebuild") shouldBe true
                    tick()
                }
                saved() shouldBe incompatible
            }
            store.write(legacy.copy(mode = QueueMode.NORMAL))
            every { engine.validateQueue(any(), any()) } throws IllegalStateException("block_protection_unavailable")
            session {
                status().contains("block_protection_unavailable") shouldBe true
                tick()
            }
            saved() shouldBe legacy
            issued shouldBe emptyList()
        }
    }

    test("an unclean shutdown invalidates the history even for a durable running snapshot") {
        withQueue {
            store.write(legacy.copy(mode = QueueMode.NORMAL))
            session(clean = false) {}
            session {
                status().contains("История действий") shouldBe true
                tick()
            }
            saved() shouldBe legacy
            issued shouldBe emptyList()
        }
    }

    test("a gap in past activity does not block explicit claims-only work or enable normal resume") {
        withQueue {
            store.write(legacy)
            session(clean = false) {}
            session {
                shouldThrow<IllegalStateException> { resume() }
                command(listOf("queue", "resume", "vanilla", legacy.id), onlyClaims = true) {}
                flush()
                tick()
                issued shouldBe listOf(0)
                complete(QueueResult.CHANGED)
                pause()
                flush()
                shouldThrow<IllegalStateException> { resume() }
                saved().next() shouldBe 1
                saved().running shouldBe false
            }
        }
    }

    test("player progress counts the entire pass and the remaining retries, including blocked retries") {
        withQueue {
            store.write(legacy.copy(mode = QueueMode.NORMAL))
            session {
                playerStatus() shouldBe "Фоновая очередь · проверено 0 из 3 · отложено 0"
                for (i in 0..1) {
                    tick()
                    complete(QueueResult.DEFERRED)
                    flush()
                }
                playerStatus() shouldBe "Фоновая очередь · проверено 2 из 3 · отложено 2"
                tick()
                complete(QueueResult.CHANGED)
                playerStatus() shouldBe "Фоновая очередь · повторная проверка · осталось проверить 2 · отложено 0"
                tick()
                complete(QueueResult.SKIPPED)
                flush()
                playerStatus() shouldBe "Фоновая очередь · повторная проверка · осталось проверить 1 · отложено 1"
                tick()
                complete(QueueResult.CHANGED)
                flush()
                playerStatus() shouldBe "Фоновая очередь · на паузе · осталось чанков — 1"
            }
        }
    }

    test("a pause is not reported as complete during a checkpoint or rollback") {
        withQueue {
            store.write(legacy.copy(mode = QueueMode.NORMAL))
            session {
                tick()
                pause()
                playerStatus()!!.contains("останавливается") shouldBe true
                every { engine.queueBusy } returns true
                flush()
                playerStatus()!!.contains("останавливается") shouldBe true
                every { engine.queueBusy } returns false
                complete(QueueResult.HALT)
                playerStatus()!!.contains("на паузе") shouldBe true
            }
        }
    }

    test("a pending confirmation protects its area without stalling unrelated queue work") {
        withQueue {
            store.write(legacy.copy(mode = QueueMode.NORMAL))
            session {
                every { engine.manualPending } returns true
                every { engine.awaitingConfirmation(legacy.chunk(1)) } returns true
                tick()
                complete(QueueResult.CHANGED)
                tick()
                playerStatus()!!.contains("ждёт подтверждения участка") shouldBe true
                val snapshot = debug()
                snapshot.contains("queue=confirmation remaining=2/3") shouldBe true
                summary() shouldBe "В очереди чанков — 2 из 3"
                snapshot.contains("id=") shouldBe false
                debug() shouldBe snapshot
                issued shouldBe listOf(0)
                every { engine.manualPending } returns false
                tick()
                debug().contains("queue=running") shouldBe true
                issued shouldBe listOf(0, 1)
                complete(QueueResult.CHANGED)
            }
        }
    }

    test("restored work waits for manual commands and server load and stops on a protection change") {
        withQueue {
            store.write(legacy.copy(mode = QueueMode.NORMAL))
            session {
                every { engine.manualPending } returns true
                every { engine.awaitingConfirmation(legacy.chunk(0)) } returns true
                tick()
                every { engine.manualPending } returns false
                every { plugin.server.tps } returns doubleArrayOf(18.9)
                tick()
                every { plugin.server.tps } returns doubleArrayOf(20.0)
                every { plugin.server.averageTickTime } returns 41.0
                tick()
                every { plugin.server.averageTickTime } returns 12.0
                every { plugin.server.pluginManager.isPluginEnabled("Lands") } returns true
                tick()
                flush()
                status().contains("Изменились защиты") shouldBe true
                debug().contains("queue=failed") shouldBe true
                debug().contains("failureStage=dispatch") shouldBe true
                summary() shouldBe "Очередь остановлена из-за ошибки"
                debug().contains("Изменились защиты") shouldBe false
            }
            saved() shouldBe legacy
            issued shouldBe emptyList()
        }
    }

    test("failed resume never issues work, even if the shutdown write can succeed") {
        withQueue {
            store.write(legacy)
            session {
                blockStore()
                resume()
                flush()
                flush()
                tick()
                status().contains("сохранено=false") shouldBe true
                status().contains("ошибка") shouldBe true
                unblockStore()
            }
            saved() shouldBe legacy
            session { tick() }
            issued shouldBe emptyList()
        }
    }

    test("if even the shutdown pause fails the old running file cannot revive on the next boot") {
        for (mode in listOf(QueueMode.NORMAL, QueueMode.CLAIMS_ONLY)) withQueue {
            session {}
            store.write(legacy.copy(mode = mode))
            shouldThrow<ExecutionException> {
                session {
                    blockStore()
                    pause()
                    flush()
                    tick()
                    status().contains("сохранено=false") shouldBe true
                }
            }
            unblockStore()
            saved().running shouldBe true
            session {
                val reason = if (mode == QueueMode.NORMAL) "История действий" else "штатной остановки"
                status().contains(reason) shouldBe true
                tick()
            }
            saved() shouldBe legacy
            issued shouldBe emptyList()
        }
    }
})

private fun withQueue(test: QueueFixture.() -> Unit) {
    MockBukkitTestRuntime.open().use { paper ->
        val fixture = QueueFixture(paper.addSimpleWorld("vanilla").uid, paper.addSimpleWorld("reference").uid)
        try { fixture.test() } finally { fixture.root.toFile().deleteRecursively() }
    }
}

private class QueueFixture(target: UUID, reference: UUID) {
    val root = createTempDirectory("arcregen-restart-")
    val store = queueStore(root)
    val settings = RegenSettings.read(YamlConfiguration().apply {
        set("managed-vanilla", true)
        set("worlds", listOf(mapOf("target" to "vanilla", "reference" to "reference", "inactivity-hours" to 720)))
    })
    val legacy = QueuePlan(target, reference, 555L, listOf(SavedRegion(0, 0, BitSet().apply { set(0, 3) })),
        0, 0, 0, 3, guardKey = queueGuardKey(settings, false, false, "1.21.11"))
    val issued = mutableListOf<Int>()
    val budgets = mutableListOf<Long>()
    val exceptions = mutableListOf<Set<EntityType>>()
    val claimsOnlyRuns = mutableListOf<Boolean>()
    private lateinit var completion: (QueueResult) -> Unit
    val engine = mockk<RegenEngine>(relaxed = true) {
        every { writeBlocker } returns null
        every { blockProviders.names() } returns emptySet()
        every { queued(any(), any(), any(), any(), any(), any()) } answers {
            issued.add(secondArg())
            budgets.add(thirdArg<QueueSpeed>().tickNanos)
            exceptions.add(arg(3))
            claimsOnlyRuns.add(arg(4))
            completion = lastArg()
        }
    }
    val plugin = mockk<JavaPlugin> {
        every { dataPath } returns root
        every { logger } returns Logger.getAnonymousLogger().apply { level = Level.OFF }
        every { server.minecraftVersion } returns "1.21.11"
        every { server.pluginManager.isPluginEnabled(any<String>()) } returns false
        every { server.averageTickTime } returns 12.0
        every { server.tps } returns doubleArrayOf(20.0)
    }
    private val callbacks = LinkedBlockingQueue<Runnable>()
    fun complete(result: QueueResult) = completion(result)
    fun saved() = checkNotNull(store.loadOrNull())
    fun flush() = checkNotNull(callbacks.poll(5, SECONDS)).run()
    fun WorldQueue.pause() = command(listOf("queue", "pause")) {}
    fun WorldQueue.resume() = command(listOf("queue", "resume", "vanilla", legacy.id)) {}
    fun WorldQueue.resumeClaims() = command(listOf("queue", "resume", "vanilla", legacy.id), onlyClaims = true) {}

    fun blockStore() {
        Files.move(store.path, root.resolve("held"))
        Files.createDirectory(store.path)
    }

    fun unblockStore() {
        Files.delete(store.path)
        Files.move(root.resolve("held"), store.path)
    }

    fun session(clean: Boolean = true, adaptive: Boolean = false, test: WorldQueue.() -> Unit) {
        callbacks.clear()
        val handle = mockk<ScheduledTask>(relaxed = true)
        val tasks = LifecycleTaskScope(mockk<TaskScheduler> {
            every { runSync(any()) } answers { callbacks.add(firstArg()); handle }
        })
        val activity = ActivityLedger(root.resolve("wilderness"))
        val queue = WorldQueue(plugin, tasks, settings.copy(adaptiveQueue = adaptive), activity, engine)
        try {
            val previous = activity.load().get(5, SECONDS)
            activity.start(previous)
            activity.watch(legacy.target, 50)
            queue.attach(queue.load().get(5, SECONDS), previous)
            queue.test()
        } finally {
            val drain = queue.closeAsync()
            tasks.close()
            CompletableFuture.allOf(drain, activity.closeAsync(clean, drain)).get(5, SECONDS)
        }
    }
}
