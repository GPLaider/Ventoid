package com.ventoid.app.installer

import com.ventoid.app.usb.BlockDeviceDriver
import java.io.IOException
import java.nio.ByteBuffer

/**
 * Shared chunked sector writes for installer and updater.
 *
 * Each device write covers at most [MAX_CHUNK_BYTES] (rounded down to a whole
 * number of blocks) and wraps the caller's array without copying so the driver
 * observes every chunk separately.
 */
internal object SectorWriter {
    const val MAX_CHUNK_BYTES = 2 * 1024 * 1024
    const val CHUNK_SECTORS: Long = 1L * MAX_CHUNK_BYTES / VentoyConstants.SECTOR_SIZE
}

/**
 * Writes [length] bytes from [data] starting at [dataOffset] to [blockOffset].
 *
 * The full source slice, positive block-aligned length, and block range are
 * validated before any write. Data is handed to [BlockDeviceDriver.write] in
 * chunks of at most 2 MiB via [ByteBuffer.wrap] with no copying.
 */
@Throws(IOException::class)
internal fun BlockDeviceDriver.writeSectorsChunked(
    blockOffset: Long,
    data: ByteArray,
    dataOffset: Int = 0,
    length: Int = data.size,
) {
    val sectorSize = blockSize
    require(sectorSize in 1..SectorWriter.MAX_CHUNK_BYTES) {
        "blockSize must be in 1..${SectorWriter.MAX_CHUNK_BYTES}"
    }
    require(dataOffset >= 0) { "Source offset must not be negative" }
    require(length > 0) { "Length must be positive" }
    require(dataOffset <= data.size && length <= data.size - dataOffset) {
        "Source range exceeds data size (${data.size})"
    }
    require(length % sectorSize == 0) {
        "Length must be a multiple of blockSize ($sectorSize)"
    }
    val sectorCount = (length / sectorSize).toLong()
    require(blockOffset >= 0L) { "Block offset must not be negative" }
    require(blockOffset <= blocks && sectorCount <= blocks - blockOffset) {
        "Write range exceeds device size ($blocks blocks)"
    }

    val sectorsPerChunk = SectorWriter.MAX_CHUNK_BYTES / sectorSize
    val chunkBytes = sectorsPerChunk * sectorSize
    var offset = blockOffset
    var position = dataOffset
    var remaining = length
    while (remaining > 0) {
        val count = minOf(chunkBytes, remaining)
        write(offset, ByteBuffer.wrap(data, position, count))
        offset += count / sectorSize
        position += count
        remaining -= count
    }
}
