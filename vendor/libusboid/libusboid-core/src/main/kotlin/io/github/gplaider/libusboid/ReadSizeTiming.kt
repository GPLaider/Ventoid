package io.github.gplaider.libusboid

import java.io.IOException

enum class ReadSizePath { REFERENCE, FOUR_SHORT, ONE_LONG }

data class ReadSizeTiming(
    val fourShort: ReadMeasurement,
    val oneLong: ReadMeasurement,
    val longWins: Int,
    /** Median time for four 2 MiB commands divided by time for one 8 MiB command. */
    val pairedSpeedup: Double,
)

/**
 * Read stable regions on a dedicated handle. Both measured paths use the
 * same fixed queue and check every byte against a synchronous reference.
 * Alternate order at distinct LBAs after one excluded warm-up pair.
 */
fun ScsiBlockDevice.compareReadSizes(
    beforeRead: (ReadSizePath, Int, Int) -> Unit = { _, _, _ -> },
): ReadSizeTiming {
    return try {
        measureReadSizes(beforeRead)
    } catch (failure: Throwable) {
        runCatching { close() }
        throw failure
    }
}

private fun ScsiBlockDevice.measureReadSizes(
    beforeRead: (ReadSizePath, Int, Int) -> Unit,
): ReadSizeTiming {
    val region = 8388608
    val batch = 2097152
    val rounds = 4
    val request = streamInBytes
    check(comparisonLimitBytes == region) { "An extended handle is required" }
    check(enableQueuedReadback(adaptive = false)) { "A fixed read queue is required" }
    val first = LongArray(rounds)
    val second = LongArray(rounds)
    val reference = ByteArray(region)
    val last = blockCount - region / blockSize
    val stages = 3 * (rounds + 1)
    var stage = 0
    for (round in -1 until rounds) {
        val lba = if (round == -1) last / 2 else
            last / (rounds - 1) * round + last % (rounds - 1) * round / (rounds - 1)
        beforeRead(ReadSizePath.REFERENCE, stage++, stages)
        check(readForVerification(lba, reference, 0, region) == region)
        repeat(2) { i ->
            val wide = (round + i) % 2 != 0
            beforeRead(if (wide) ReadSizePath.ONE_LONG else ReadSizePath.FOUR_SHORT, stage++, stages)
            val size = if (wide) region else batch
            val start = System.nanoTime()
            var offset = 0
            while (offset < region) {
                val mismatch = compareVerifiedBatch(lba + offset / blockSize, reference, offset, size)
                if (mismatch >= 0) {
                    val absolute = lba * blockSize + offset + mismatch
                    throw ReadbackMismatchException(absolute, absolute / blockSize, request)
                }
                offset += size
            }
            val elapsed = System.nanoTime() - start
            if (elapsed <= 0) throw IOException("No measurable elapsed time")
            if (round >= 0) (if (wide) second else first)[round] = elapsed
        }
    }
    val result = summarizePair(request, region, first, second)
    return ReadSizeTiming(result.first, result.second, result.wins, result.speedup)
}
