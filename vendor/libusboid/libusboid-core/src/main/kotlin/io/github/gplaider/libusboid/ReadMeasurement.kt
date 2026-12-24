package io.github.gplaider.libusboid

import java.io.IOException

/** One median over an odd or even number of repeated, byte-checked reads. */
data class ReadMeasurement(
    val requestBytes: Int,
    val regionBytes: Int,
    val rounds: Int,
    val medianNs: Long,
) {
    val mebibytesPerSecond: Double get() = regionBytes * 1.0e9 / medianNs / 1048576.0
}

internal fun compareStableRegions(
    blockSize: Int,
    blockCount: Long,
    span: Int,
    maximum: Int,
    packetSize: Int,
    beforeRead: (Int, Int, Int) -> Unit,
    clock: () -> Long = System::nanoTime,
    read: (lba: Long, buffer: ByteArray, offset: Int, length: Int, request: Int) -> Unit,
): List<ReadMeasurement> {
    val candidates = listOf(16384, 65536, 131072, 262144, 1048576)
    require(maximum in candidates && span >= maximum) { "Media or command limit too small for this read check" }
    require(packetSize > 0 && 16384 % packetSize == 0) { "Unsupported bulk packet size" }
    val requests = candidates.filter { it <= maximum }
    val rounds = maxOf(3, requests.size)
    val total = rounds * (requests.size + 1)
    val timings = Array(requests.size) { LongArray(rounds) }
    val reference = ByteArray(span)
    val actual = ByteArray(span)
    val comparator = ReadbackComparator()
    val lastStart = blockCount - span / blockSize
    var completed = 0
    repeat(rounds) { round ->
        val start = lastStart / (rounds - 1) * round + lastStart % (rounds - 1) * round / (rounds - 1)
        // Split the reference into smaller SCSI commands. Never time the reference or comparison.
        beforeRead(0, completed++, total)
        var offset = 0
        while (offset < span) {
            val length = minOf(131072, span - offset)
            read(start + offset / blockSize, reference, offset, length, 16384)
            offset += length
        }
        for (step in requests.indices) {
            val index = (round + step) % requests.size
            val request = requests[index]
            beforeRead(request, completed++, total)
            actual.fill(0)
            val tick = clock()
            read(start, actual, 0, span, request)
            val elapsed = clock() - tick
            if (elapsed <= 0) throw IOException("No measurable elapsed time")
            val badByte = comparator.mismatch(reference, 0, actual, 0, span)
            if (badByte >= 0) {
                throw ReadbackMismatchException(start * blockSize + badByte, start + badByte / blockSize, request)
            }
            timings[index][round] = elapsed
        }
    }
    return requests.mapIndexed { index, size ->
        val values = timings[index].sortedArray()
        val lo = values[(rounds - 1) / 2]
        val hi = values[rounds / 2]
        ReadMeasurement(size, span, rounds, lo + (hi - lo) / 2)
    }
}
