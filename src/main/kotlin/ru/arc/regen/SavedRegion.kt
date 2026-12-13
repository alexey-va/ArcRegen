package ru.arc.regen

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.READ
import java.nio.file.attribute.BasicFileAttributes
import java.util.Arrays
import java.util.BitSet

internal const val MAX_QUEUE_REGIONS = 16_384
private const val SECTOR_BYTES = 4_096
private const val CHUNKS_PER_REGION = 32 * 32
private const val REGION_BLOCKS = 32 * 16
private val REGION_NAME = Regex("""r\.(-?[0-9]+)\.(-?[0-9]+)\.mca""")
private val REGION_COORDINATES = Int.MIN_VALUE / REGION_BLOCKS..Int.MAX_VALUE / REGION_BLOCKS

internal data class SavedRegion(val x: Int, val z: Int, val present: BitSet)

internal fun scanSavedRegions(directory: Path): List<SavedRegion> {
    if (!Files.readAttributes(directory, BasicFileAttributes::class.java, NOFOLLOW_LINKS).isDirectory) {
        throw IOException("Папка регионов должна быть обычным каталогом: $directory")
    }
    val regions = ArrayList<SavedRegion>()
    val header = ByteBuffer.allocate(SECTOR_BYTES)
    val locations = LongArray(CHUNKS_PER_REGION)
    var fileCount = 0
    Files.newDirectoryStream(directory, "r.*.mca").use { files ->
        for (file in files) {
            if (++fileCount > MAX_QUEUE_REGIONS) {
                throw IOException("В $directory больше $MAX_QUEUE_REGIONS файлов регионов")
            }
            val name = file.fileName.toString()
            val match = REGION_NAME.matchEntire(name) ?: throw IOException("Некорректное имя региона: $file")
            val x = match.groupValues[1].toIntOrNull()
            val z = match.groupValues[2].toIntOrNull()
            if (x == null || z == null || x !in REGION_COORDINATES || z !in REGION_COORDINATES ||
                name != "r.$x.$z.mca"
            ) {
                throw IOException("Некорректные координаты региона: $file")
            }
            if (!Files.readAttributes(file, BasicFileAttributes::class.java, NOFOLLOW_LINKS).isRegularFile) {
                throw IOException("Регион должен быть обычным файлом: $file")
            }
            val present = readSavedChunks(file, header, locations)
            if (!present.isEmpty) regions.add(SavedRegion(x, z, present))
        }
    }
    regions.sortWith(compareBy(SavedRegion::z, SavedRegion::x))
    return regions
}

private fun readSavedChunks(file: Path, header: ByteBuffer, locations: LongArray): BitSet {
    var lastFailure: IOException? = null
    // Saving may change the header and file length while we read them.
    repeat(3) {
        try {
            return FileChannel.open(file, READ, NOFOLLOW_LINKS).use { readLocations(it, header, locations) }
        } catch (failure: IOException) {
            lastFailure = failure
        }
    }
    throw IOException("Не удалось прочитать регион $file: ${lastFailure?.message}", lastFailure)
}

private fun readLocations(channel: FileChannel, header: ByteBuffer, locations: LongArray): BitSet {
    header.clear()
    while (header.hasRemaining()) {
        if (channel.read(header) <= 0) throw IOException("неполная таблица чанков")
    }
    header.flip()
    val length = channel.size()
    if (length < 2 * SECTOR_BYTES) throw IOException("неполный заголовок Anvil")
    val present = BitSet(CHUNKS_PER_REGION)
    var count = 0
    for (index in 0 until CHUNKS_PER_REGION) {
        val location = header.getInt()
        if (location == 0) continue
        val sector = location ushr 8
        val sectors = location and 0xff
        // A live region file may only be padded to a full sector when it closes.
        val firstSector = sector * SECTOR_BYTES.toLong()
        val lastSector = (sector + sectors - 1) * SECTOR_BYTES.toLong()
        val minimumLength = maxOf(firstSector + 5, lastSector + 1)
        if (sector < 2 || sectors == 0 || minimumLength > length) {
            throw IOException("запись чанка $index указывает на недопустимые секторы ($sector, $sectors)")
        }
        locations[count++] = location.toLong() and 0xffff_ffffL
        present.set(index)
    }
    Arrays.sort(locations, 0, count)
    var endSector = 2L
    for (index in 0 until count) {
        val location = locations[index]
        val sector = location ushr 8
        if (sector < endSector) throw IOException("записи чанков пересекаются у сектора $sector")
        endSector = sector + (location and 0xff)
    }
    return present
}
