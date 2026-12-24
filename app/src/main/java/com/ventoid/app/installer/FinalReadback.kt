package com.ventoid.app.installer

import com.ventoid.app.usb.BlockDeviceDriver
import io.github.gplaider.libusboid.ReadbackComparator
import java.io.IOException
import java.nio.ByteBuffer

/**
 * Read-only final verification against a block device. One 1 MiB buffer is
 * reused across bounded, sector-aligned read windows.
 */
internal class FinalReadback(private val device: BlockDeviceDriver) {
    private val buffer = ByteArray(READ_BUFFER_BYTES)
    private val comparator = ReadbackComparator()

    @Throws(IOException::class)
    fun verify(
        startSector: Long,
        expected: ByteArray,
        length: Int = expected.size,
        onCompared: ((Int) -> Unit)? = null,
    ) {
        val sectorSize = device.blockSize
        require(sectorSize > 0) { "blockSize must be positive" }
        require(sectorSize <= READ_BUFFER_BYTES) { "blockSize exceeds read buffer size" }
        require(length > 0) { "Length must be positive" }
        require(length <= expected.size) { "Length exceeds expected data size (${expected.size})" }
        require(length % sectorSize == 0) {
            "Length must be a multiple of blockSize ($sectorSize)"
        }
        val totalBlocks = device.blocks
        require(totalBlocks >= 0L) { "Block count must not be negative" }
        require(startSector >= 0L) { "Start sector must not be negative" }
        val sectorCount = (length / sectorSize).toLong()
        require(startSector <= totalBlocks && sectorCount <= totalBlocks - startSector) {
            "Read range exceeds device size ($totalBlocks blocks)"
        }

        val bytesPerChunk = (READ_BUFFER_BYTES / sectorSize) * sectorSize
        var sector = startSector
        var expectedOffset = 0
        var remaining = length
        while (remaining > 0) {
            val count = minOf(bytesPerChunk, remaining)
            val window = ByteBuffer.wrap(buffer, 0, count)
            device.read(sector, window)
            if (window.position() != count || window.limit() != count || window.remaining() != 0) {
                throw IOException(
                    "Read-back returned invalid buffer state at sector $sector: " +
                        "position=${window.position()} limit=${window.limit()} expected=$count",
                )
            }
            val index = comparator.mismatch(expected, expectedOffset, buffer, 0, count)
            if (index >= 0) {
                val badOffsetInRegion = (length - remaining) + index
                val badAbsoluteByte = startSector * sectorSize + badOffsetInRegion
                val badSector = startSector + badOffsetInRegion / sectorSize
                val wanted = expected[expectedOffset + index].toInt() and 0xFF
                val found = buffer[index].toInt() and 0xFF
                throw IOException(
                    "Read-back mismatch at absolute byte $badAbsoluteByte (sector $badSector): " +
                        "expected 0x${wanted.toString(16)}, found 0x${found.toString(16)}",
                )
            }
            sector += count / sectorSize
            expectedOffset += count
            remaining -= count
            onCompared?.invoke(length - remaining)
        }
    }

    private companion object {
        const val READ_BUFFER_BYTES = 1024 * 1024
    }
}
