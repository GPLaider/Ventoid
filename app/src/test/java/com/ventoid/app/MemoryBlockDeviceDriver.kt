package com.ventoid.app

import com.ventoid.app.usb.BlockDeviceDriver
import java.io.IOException
import java.nio.ByteBuffer

/**
 * In-memory BlockDeviceDriver for unit tests.
 */
class MemoryBlockDeviceDriver(
    private val sizeBytes: Long,
    override val blockSize: Int,
) : BlockDeviceDriver {

    init {
        require(blockSize > 0) { "Block size must be positive" }
        require(sizeBytes >= 0) { "Size must be non-negative" }
        require(sizeBytes % blockSize == 0L) {
            "Size must be multiple of block size"
        }
        require(sizeBytes <= Int.MAX_VALUE) { "Size must fit in an Int" }
    }

    val backingBuffer: ByteArray by lazy { ByteArray(sizeBytes.toInt()) }
    override val blocks: Long = sizeBytes / blockSize

    @Throws(IOException::class)
    override fun read(deviceOffset: Long, buffer: ByteBuffer) {
        val start = (deviceOffset * blockSize).toInt()
        val len = buffer.remaining()
        if (start + len > backingBuffer.size) throw IOException("Read past end")
        buffer.put(backingBuffer, start, len)
    }

    @Throws(IOException::class)
    override fun write(deviceOffset: Long, buffer: ByteBuffer) {
        val start = (deviceOffset * blockSize).toInt()
        val len = buffer.remaining()
        if (start + len > backingBuffer.size) throw IOException("Write past end")
        buffer.get(backingBuffer, start, len)
    }
}
