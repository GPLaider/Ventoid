package io.github.gplaider.libusboid

import java.io.Closeable

/**
 * Random-access SCSI block device interface operating on explicit logical block addresses (LBAs).
 */
interface BlockDevice : Closeable {
    /** Logical block size in bytes (power of two in 512..65536). */
    val blockSize: Int

    /** Total number of addressable logical blocks (`lastBlockAddress + 1`). */
    val blockCount: Long

    /** Total capacity in bytes (`blockCount * blockSize`). */
    val sizeBytes: Long

    /**
     * Reads [length] bytes (must be a multiple of [blockSize]) starting at [lba]
     * into [buffer] at [offset]. Returns the number of bytes read.
     */
    fun readBlocks(
        lba: Long,
        buffer: ByteArray,
        offset: Int = 0,
        length: Int = buffer.size - offset,
    ): Int

    /**
     * Writes [length] bytes (must be a multiple of [blockSize]) from [buffer] at [offset]
     * starting at [lba]. Never replays a write after an ambiguous completion; throws
     * [WriteUncertainException] instead.
     */
    fun writeBlocks(
        lba: Long,
        buffer: ByteArray,
        offset: Int = 0,
        length: Int = buffer.size - offset,
    )

    /** Flushes volatile device caches using SYNCHRONIZE CACHE(10/16). */
    fun flush()

    override fun close()
}

/**
 * Sequential cursor-based extension of [BlockDevice], matching rufid's SeekableBlockDevice contract.
 */
interface SeekableBlockDevice : BlockDevice {
    val positionBytes: Long

    fun seek(byteOffset: Long)

    fun read(
        buffer: ByteArray,
        offset: Int = 0,
        length: Int = buffer.size - offset,
    ): Int

    fun write(
        buffer: ByteArray,
        offset: Int = 0,
        length: Int = buffer.size - offset,
    )
}
