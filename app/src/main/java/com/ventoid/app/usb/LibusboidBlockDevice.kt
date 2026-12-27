package com.ventoid.app.usb

import com.ventoid.app.util.VentoidFileLogger
import io.github.gplaider.libusboid.CacheSyncUnsupportedException
import io.github.gplaider.libusboid.ScsiBlockDevice
import java.io.IOException
import java.nio.ByteBuffer

/**
 * [BlockDeviceDriver] over an initialized libusboid [ScsiBlockDevice].
 * The factory owns initialization and the session owns closing the disk.
 * Requests are chunked to the disk's verified write limit; writes use only the
 * verified batch path. A one-time cache-sync preflight runs before the first
 * nonempty write so a drive that rejects SYNCHRONIZE CACHE fails with
 * [io.github.gplaider.libusboid.CacheSyncUnsupportedException] before any data
 * is written.
 */
internal class LibusboidBlockDevice(
    private val disk: ScsiBlockDevice,
    private val onCacheSyncOutcome: (String) -> Unit = {},
) : BlockDeviceDriver {

    init {
        // Sparse, non-contiguous transfer patterns need both safeguards enabled.
        disk.enableAdaptiveReadback()
        disk.enableHighLbaChecks()
    }

    override val blockSize: Int
        get() = disk.blockSize

    override val blocks: Long
        get() = disk.blockCount

    /** Latches after any transport failure; later I/O fails before reaching the disk. */
    private var failed = false

    /** Set once the pre-write SYNCHRONIZE CACHE preflight has succeeded. */
    private var cacheSyncVerified = false

    private fun validate(deviceOffset: Long, length: Int) {
        require(deviceOffset >= 0) { "Negative block offset: $deviceOffset" }
        require(length >= 0) { "Negative length: $length" }
        require(length % blockSize == 0) {
            "Length $length is not a multiple of block size $blockSize"
        }
        val neededBlocks = (length / blockSize).toLong()
        require(deviceOffset <= blocks - neededBlocks) {
            "Request at block $deviceOffset for $neededBlocks blocks exceeds block count $blocks"
        }
    }

    private fun maxChunkBytes(): Int =
        (disk.verifiedWriteLimitBytes / blockSize).coerceAtLeast(1) * blockSize

    private fun failedState(): IOException = IOException("Block device is in a failed state")

    /**
     * Requires a successful cache sync before the first write, because verified
     * writes synchronize after overwriting data and cannot tolerate a rejected
     * command at that point. libusboid performs the 16-to-10 command fallback
     * and throws CacheSyncUnsupportedException without touching the media.
     */
    private fun verifyCacheSyncSupport() {
        try {
            disk.requireCacheSyncSupported()
        } catch (error: CacheSyncUnsupportedException) {
            reportCacheSyncOutcome("unsupported")
            throw error
        } catch (error: Throwable) {
            reportCacheSyncOutcome("failed:${error.javaClass.simpleName}")
            throw error
        }
        reportCacheSyncOutcome("supported")
    }

    private fun reportCacheSyncOutcome(outcome: String) {
        VentoidFileLogger.log("USB cache-sync preflight: $outcome")
        runCatching { onCacheSyncOutcome(outcome) }
    }

    @Throws(IOException::class)
    override fun read(deviceOffset: Long, buffer: ByteBuffer) {
        require(!buffer.isReadOnly) { "Read destination buffer is read-only" }
        transfer(deviceOffset, buffer, writing = false)
    }

    @Throws(IOException::class)
    override fun write(deviceOffset: Long, buffer: ByteBuffer) {
        transfer(deviceOffset, buffer, writing = true)
    }

    private fun transfer(deviceOffset: Long, buffer: ByteBuffer, writing: Boolean) {
        val length = buffer.remaining()
        validate(deviceOffset, length)
        if (failed) throw failedState()
        val start = buffer.position()
        val cap = maxChunkBytes()
        val hasArray = buffer.hasArray()
        val array: ByteArray = if (hasArray) buffer.array() else ByteArray(minOf(length, cap))
        val base = if (hasArray) buffer.arrayOffset() + start else 0
        val dup: ByteBuffer? = if (hasArray) null else buffer.duplicate()
        var done = 0
        try {
            if (writing && length > 0 && !cacheSyncVerified) {
                verifyCacheSyncSupport()
                cacheSyncVerified = true
            }
            while (done < length) {
                val chunk = minOf(length - done, cap)
                val offset = deviceOffset + (done / blockSize).toLong()
                val arrayOffset = if (hasArray) base + done else 0
                if (writing) {
                    dup?.get(array, 0, chunk)
                    disk.writeVerifiedBatch(offset, array, arrayOffset, chunk)
                } else {
                    val got = if (cacheSyncVerified) {
                        disk.readForVerification(offset, array, arrayOffset, chunk)
                    } else {
                        disk.readBlocks(offset, array, arrayOffset, chunk)
                    }
                    if (got != chunk) throw IOException("Short read: expected $chunk bytes, got $got")
                    dup?.put(array, 0, chunk)
                }
                done += chunk
            }
            buffer.position(start + length)
        } catch (t: Throwable) {
            failed = true
            throw t
        }
    }
}
