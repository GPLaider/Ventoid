package com.ventoid.app.usb

import java.io.IOException
import java.nio.ByteBuffer

/**
 * Block device addressed by logical blocks rather than bytes.
 *
 * Offsets are logical block numbers. Transfer lengths are `buffer.remaining()`
 * bytes and must be a multiple of `blockSize`. The buffer position advances
 * only on success. A read destination must not be read-only. Calls are
 * synchronous and not thread-safe.
 */
interface BlockDeviceDriver {
    /** Logical block size in bytes. */
    val blockSize: Int

    /** Total number of addressable logical blocks (not bytes). */
    val blocks: Long

    /**
     * Reads `buffer.remaining()` bytes starting at [deviceOffset] into [buffer].
     *
     * @throws IllegalArgumentException if the offset or length is invalid, or [buffer] is read-only.
     * @throws IOException if the transfer fails or the device has failed.
     */
    @Throws(IOException::class)
    fun read(deviceOffset: Long, buffer: ByteBuffer)

    /**
     * Writes `buffer.remaining()` bytes starting at [deviceOffset] from [buffer].
     *
     * @throws IllegalArgumentException if the offset or length is invalid.
     * @throws IOException if the transfer fails or the device has failed.
     */
    @Throws(IOException::class)
    fun write(deviceOffset: Long, buffer: ByteBuffer)
}
