package io.github.gplaider.libusboid

import java.io.IOException

enum class ReadbackPath { REFERENCE, SYNCHRONOUS, QUEUED }

/** Includes the exact comparison and the checked status for both measured paths. */
data class ReadbackTiming(
    val synchronous: ReadMeasurement,
    val queued: ReadMeasurement,
    val queuedWins: Int,
    /** Median of sync nanoseconds divided by queued nanoseconds within each pair. */
    val pairedSpeedup: Double,
)

internal fun ScsiBlockDevice.measureReadbackPaths(
    requestBytes: Int,
    beforeRead: (ReadbackPath, Int, Int) -> Unit,
    clock: () -> Long = System::nanoTime,
): ReadbackTiming {
    val bytes = 2097152
    val rounds = 8
    val reference = ByteArray(bytes)
    val scratch = ByteArray(bytes)
    val comparator = ReadbackComparator()
    val last = blockCount - bytes / blockSize
    val sync = LongArray(rounds)
    val queued = LongArray(rounds)
    var done = 0
    val total = (rounds + 1) * 3
    for (round in -1 until rounds) {
        val step = maxOf(0, round).toLong()
        val lba = if (round < 0) last / 2 else
            last / (rounds - 1) * step + last % (rounds - 1) * step / (rounds - 1)
        beforeRead(ReadbackPath.REFERENCE, done++, total)
        for (offset in 0 until bytes step 131072) {
            readBlocks(lba + offset / blockSize, reference, offset, 131072)
        }
        repeat(2) { index ->
            val useQueue = (round + index) % 2 != 0
            beforeRead(if (useQueue) ReadbackPath.QUEUED else ReadbackPath.SYNCHRONOUS, done++, total)
            val start = clock()
            val mismatch = if (useQueue) {
                compareVerifiedBatch(lba, reference, 0, bytes)
            } else {
                readForVerification(lba, scratch, 0, bytes)
                comparator.mismatch(reference, 0, scratch, 0, bytes)
            }
            val elapsed = clock() - start
            if (mismatch >= 0) {
                val absolute = lba * blockSize + mismatch
                throw ReadbackMismatchException(absolute, absolute / blockSize, requestBytes)
            }
            if (elapsed <= 0L) throw IOException("No measurable elapsed time")
            if (round >= 0) (if (useQueue) queued else sync)[round] = elapsed
        }
    }
    val results = summarizePair(requestBytes, bytes, sync, queued)
    return ReadbackTiming(results.first, results.second, results.wins, results.speedup)
}

internal data class PairSummary(
    val first: ReadMeasurement,
    val second: ReadMeasurement,
    val wins: Int,
    val speedup: Double,
)

/** Both input arrays are private samples and are sorted in place after pairing. */
internal fun summarizePair(requestBytes: Int, bytes: Int, a: LongArray, b: LongArray): PairSummary {
    val rounds = a.size
    require(rounds >= 2 && rounds % 2 == 0 && rounds == b.size)
    require(a.all { it > 0 } && b.all { it > 0 })
    val ratios = DoubleArray(rounds) { a[it].toDouble() / b[it] }.sortedArray()
    val wins = b.indices.count { b[it] < a[it] }
    val upper = rounds / 2
    fun summary(ns: LongArray): ReadMeasurement {
        ns.sort()
        val low = ns[upper - 1]
        return ReadMeasurement(requestBytes, bytes, rounds, low + (ns[upper] - low) / 2)
    }
    return PairSummary(summary(a), summary(b), wins, (ratios[upper - 1] + ratios[upper]) / 2)
}
