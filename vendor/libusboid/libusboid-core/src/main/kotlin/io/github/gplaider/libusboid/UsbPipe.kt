package io.github.gplaider.libusboid

import java.io.Closeable

/**
 * Injectable sleep hook so BOT recovery and TEST UNIT READY polling can be tested
 * deterministically on the JVM without wall-clock delays.
 */
fun interface Sleeper {
    fun sleep(millis: Long)

    companion object {
        val THREAD: Sleeper = Sleeper { millis ->
            if (millis <= 0L) return@Sleeper
            try {
                Thread.sleep(millis)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
    }
}

/**
 * Pure JVM transport abstraction over a single USB Mass Storage Bulk-Only Transport (BOT)
 * interface. Implemented on Android via `UsbDeviceConnection` and in unit tests via fakes.
 */
interface UsbBulkPipe : Closeable {
    val label: String
    val interfaceId: Int
    val alternateSetting: Int
    val inEndpointAddress: Int
    val outEndpointAddress: Int
    val inMaxPacketSize: Int
    val outMaxPacketSize: Int

    fun claimInterface(force: Boolean = true): Boolean
    fun setInterface(): Boolean
    fun releaseInterface(): Boolean

    /**
     * Synchronous bulk IN transfer into [buffer] starting at [offset] for up to [length] bytes.
     * Returns transferred byte count, or a negative value on transport error/timeout.
     */
    fun bulkIn(buffer: ByteArray, offset: Int, length: Int, timeoutMs: Int): Int

    /**
     * Synchronous bulk OUT transfer from [buffer] starting at [offset] for up to [length] bytes.
     * Returns transferred byte count, or a negative value on transport error/timeout.
     */
    fun bulkOut(buffer: ByteArray, offset: Int, length: Int, timeoutMs: Int): Int

    /**
     * Synchronous USB control transfer on EP0.
     * Returns transferred byte count (>= 0 on success for zero-length transfers), or negative on failure.
     */
    fun controlTransfer(
        requestType: Int,
        request: Int,
        value: Int,
        index: Int,
        buffer: ByteArray,
        length: Int,
        timeoutMs: Int,
    ): Int

    override fun close()
}

/**
 * Tuning and safety parameters for [BulkOnlyTransport] and [ScsiBlockDevice].
 * Defaults preserve rufid's conservative Android OTG compatibility settings.
 */
data class ScsiBlockDeviceConfig(
    val lun: Byte = 0,
    val timeoutMs: Int = 30_000,
    val maxOutChunkBytes: Int = 4 * 1024,
    val maxInChunkBytes: Int = 16 * 1024,
    val maxReadBlocksPerCommand: Int = 2048,
    val maxWriteBlocksPerCommand: Int = 8,
    val readyMaxAttempts: Int = 12,
    val readyRetryDelayMs: Long = 250L,
    val cswRetryDelayMs: Long = 20L,
    val sleeper: Sleeper = Sleeper.THREAD,
    /**
     * Ventoid compatibility opt-in for the default BOT alternate setting 0 on LUN 0.
     * When true, [ScsiBlockDevice.init] runs the bounded TEST UNIT READY probe and
     * validated READ CAPACITY path before any mass-storage class reset. Nonzero
     * alternate settings, nonzero LUNs, transport error recovery and writes keep
     * their strict reset behavior. Defaults to false for all other users.
     */
    val probeBeforeReset: Boolean = false,
) {
    init {
        require(lun in 0..15) { "BOT LUN must be in 0..15, got $lun" }
        require(timeoutMs > 0) { "timeoutMs must be positive, got $timeoutMs" }
        require(maxOutChunkBytes > 0) { "maxOutChunkBytes must be positive, got $maxOutChunkBytes" }
        require(maxInChunkBytes > 0) { "maxInChunkBytes must be positive, got $maxInChunkBytes" }
        require(maxReadBlocksPerCommand > 0) { "maxReadBlocksPerCommand must be positive" }
        require(maxWriteBlocksPerCommand > 0) { "maxWriteBlocksPerCommand must be positive" }
        require(readyMaxAttempts > 0) { "readyMaxAttempts must be positive" }
        require(readyRetryDelayMs >= 0L) { "readyRetryDelayMs must be non-negative" }
        require(cswRetryDelayMs >= 0L) { "cswRetryDelayMs must be non-negative" }
    }
}

/** Optional cap for calibration on platforms with a smaller bulk IN limit. */
interface BulkReadLimit {
    val maxReadRequestBytes: Int
}

/** Platform-specific upper bound for a single adaptive bulk OUT request. */
interface BulkWriteLimit {
    val maxWriteRequestBytes: Int
}
