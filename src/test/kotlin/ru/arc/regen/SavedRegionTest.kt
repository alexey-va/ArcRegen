package ru.arc.regen

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createTempDirectory

class SavedRegionTest : FunSpec({
    lateinit var root: Path
    val sector = 4096

    beforeEach { root = createTempDirectory("arcregen-anvil-") }
    afterEach { root.toFile().deleteRecursively() }

    test("finds only marked chunks and orders negative regions by Z then X") {
        val region = root.resolve("r.-3.-1.mca")
        val contents = regionFile(region, 5 * sector, 0 to (2 to 1), 227 to (3 to 1), 1023 to (4 to 1))
        regionFile(root.resolve("r.2.-1.mca"), 3 * sector, 1 to (2 to 1))
        regionFile(root.resolve("r.-4.0.mca"), 3 * sector, 32 to (2 to 1))
        regionFile(root.resolve("r.0.0.mca"), 2 * sector)
        Files.createFile(root.resolve("c.0.0.mcc"))
        Files.createFile(root.resolve("old.mca"))

        val regions = scanSavedRegions(root)

        regions.map { it.x to it.z } shouldBe listOf(-3 to -1, 2 to -1, -4 to 0)
        regions.map { it.present.stream().toArray().toList() } shouldBe listOf(
            listOf(0, 7 * 32 + 3, 31 * 32 + 31), listOf(1), listOf(32),
        )
        Files.readAllBytes(region).contentEquals(contents) shouldBe true
    }

    test("accepts the unpadded final sector of an open Anvil file") {
        regionFile(root.resolve("r.-1.-1.mca"), 3 * sector + 53, 65 to (2 to 2))

        scanSavedRegions(root).single().present.stream().toArray().toList() shouldBe listOf(65)
    }

    test("rejects malformed, overflowing and aliased region coordinates") {
        for (name in listOf("r.2147483648.0.mca", "r.0.-4194305.mca", "r.01.0.mca", "r.-0.0.mca", "r.x.0.mca")) {
            val file = root.resolve(name)
            regionFile(file, 2 * sector)

            val failure = shouldThrow<IOException> { scanSavedRegions(root) }
            failure.message.orEmpty().contains(name) shouldBe true
            Files.delete(file)
        }
    }

    test("rejects either truncated header sector and bad chunk locations") {
        val file = root.resolve("r.-2.4.mca")
        for ((length, diagnostic) in listOf(sector - 1 to "таблица чанков", 2 * sector - 1 to "заголовок Anvil")) {
            regionFile(file, length)
            val failure = shouldThrow<IOException> { scanSavedRegions(root) }
            failure.message.orEmpty().contains(diagnostic) shouldBe true
        }
        for (location in listOf(0 to 1, 1 to 1, 2 to 0, 2 to 2, 0xff_ffff to 255)) {
            regionFile(file, 3 * sector, 11 to location)
            val failure = shouldThrow<IOException> { scanSavedRegions(root) }
            failure.message.orEmpty().contains("чанка 11") shouldBe true
        }
        regionFile(file, 2 * sector + 4, 8 to (2 to 1))
        shouldThrow<IOException> { scanSavedRegions(root) }
    }

    test("rejects overlapping allocations even when each entry is within the file") {
        regionFile(root.resolve("r.0.0.mca"), 4 * sector, 1 to (3 to 1), 5 to (2 to 2))

        val failure = shouldThrow<IOException> { scanSavedRegions(root) }
        failure.message.orEmpty().contains("пересекаются") shouldBe true
    }

    test("does not follow a linked region file or region directory") {
        val nested = Files.createDirectory(root.resolve("elsewhere"))
        val target = nested.resolve("r.0.0.mca")
        regionFile(target, 3 * sector, 0 to (2 to 1))
        val fileLink = Files.createSymbolicLink(root.resolve("r.0.0.mca"), target)
        val directoryLink = Files.createSymbolicLink(root.resolve("linked-region"), nested)
        try {
            shouldThrow<IOException> { scanSavedRegions(root) }.message.orEmpty().contains("r.0.0.mca") shouldBe true
            shouldThrow<IOException> { scanSavedRegions(directoryLink) }.message.orEmpty().contains("linked-region") shouldBe true
        } finally {
            Files.deleteIfExists(fileLink)
            Files.deleteIfExists(directoryLink)
        }
    }
})

private fun regionFile(path: Path, size: Int, vararg entries: Pair<Int, Pair<Int, Int>>): ByteArray {
    val contents = ByteBuffer.allocate(size)
    for ((slot, position) in entries) {
        val (offset, sectors) = position
        contents.putInt(slot * Int.SIZE_BYTES, (offset shl 8) or sectors)
    }
    return contents.array().also { Files.write(path, it) }
}
