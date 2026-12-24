package io.github.gplaider.libusboid

/**
 * Every sample consumes fresh consecutive bytes of one WRITE. Only a good
 * CSW allows the containing session to adopt the result. A full grouped
 * command has room to measure the qualified ceiling without a short tail.
 */
internal class QualifiedProbe(
    private val ceiling: Int,
    val commandBytes: Int,
    private val compareAlternative: Boolean = false,
    private val recentCeilingNs: Long = 0L,
) : TransferPortions {
    override var requestBytes = SMALL
        private set
    var stalled = false
        private set

    private enum class Phase { FIRST, CONFIRM_SMALL, SECOND, LARGE, FULL, CHECK, ALTERNATIVE, CONFIRM_RATE, DONE }
    private var phase = Phase.FIRST
    private var firstNs = 0L
    private var secondNs = 0L
    private var samples: LongArray? = null
    private var sampleCount = 0
    private var bestBytes = 0
    private var bestNs = 0L
    private var rateNs = 0L
    private var plateau = false
    var confirmedAlternative = false
        private set

    override fun transferred(bytes: Int, ns: Long) {
        if (phase != Phase.DONE && phase != Phase.LARGE && bytes != requestBytes) return stall()
        when (phase) {
            Phase.FIRST -> {
                if (ns <= 0 || ns >= 100000000L) return stall()
                if (ns >= bytes * 1000L) {
                    if (commandBytes != BATCH || recentCeilingNs != 0L) return stall()
                    phase = Phase.CONFIRM_SMALL
                } else {
                    startMeasurement(ns)
                }
            }
            Phase.CONFIRM_SMALL -> {
                // A scheduling pause may span the first transfer. Keep using
                // the conservative size until *two* fresh requests are fast.
                if (ns <= 0 || ns >= bytes * 250L) return stall()
                if (firstNs == 0L) firstNs = ns else startMeasurement(maxOf(firstNs, ns))
            }
            Phase.FULL -> {
                val budget = firstNs * (bytes / SMALL)
                if (ns <= 0 || ns >= 100_000_000L * (ceiling / 262144)) return stall()
                // Skip extra calls when the ceiling already costs less than four
                // small requests. Slower data can hide a faster intermediate size.
                if (!compareAlternative && ns <= firstNs * 4) {
                    return finish(ceiling)
                }
                if (ns >= 100_000_000L && ns > budget) return stall()
                evaluateCeiling(ns)
            }
            Phase.CHECK -> {
                if (ns <= 0 || ns >= SMALL * 1000L) return stall()
                val small = checkNotNull(samples)
                small[sampleCount++] = ns
                if (sampleCount == small.size) {
                    small.sort()
                    firstNs = small[2]
                    compareSmaller()
                }
            }
            Phase.ALTERNATIVE -> {
                if (ns <= 0 || ns >= 100_000_000L) return stall()
                var cost = ns * (ceiling / requestBytes)
                // A quarter-sized transfer with roughly a quarter of the
                // delay points to a byte-rate limit. Do not chase one lucky
                // sub-millisecond sample at the next smaller size.
                val proportional = requestBytes > MEDIUM && followsByteRate(cost.toDouble(), secondNs)
                val confirmSmall = proportional && bestBytes == SMALL
                if (confirmSmall) {
                    bestBytes = ceiling
                    bestNs = secondNs
                }
                if (plateau) {
                    // Similar blocking times at 1 MiB and 256 KiB can mean
                    // a size threshold below both. Measure three 64 KiB
                    // portions if the first one is at least competitive.
                    if (sampleCount == 0 && cost > bestNs * 2) return finish(bestBytes)
                    val times = checkNotNull(samples)
                    times[sampleCount++] = ns
                    if (sampleCount < times.size) return
                    times.sort()
                    cost = times[1] * (ceiling / MEDIUM)
                    confirmedAlternative = cost * 10 <= bestNs * 9
                }
                if (cost * 10 <= bestNs * 9) {
                    bestNs = cost
                    bestBytes = requestBytes
                }
                if (confirmSmall) {
                    // A short run of tiny transfers may have escaped a rate
                    // limiter's billing interval. Time a full quarter of the
                    // ceiling, stopping as soon as the small size cannot win.
                    sampleCount = 0
                    requestBytes = SMALL
                    phase = Phase.CONFIRM_RATE
                } else if (requestBytes > MEDIUM && secondNs >= 3000000L && ns * 2 >= secondNs) {
                    plateau = true
                    samples = LongArray(3)
                    sampleCount = 0
                    requestBytes = MEDIUM
                } else if (!proportional && requestBytes > MEDIUM &&
                    firstNs * (ceiling / MEDIUM) * 2 < bestNs) {
                    requestBytes = MEDIUM
                } else {
                    finish(bestBytes)
                }
            }
            Phase.CONFIRM_RATE -> {
                if (ns <= 0 || ns >= SMALL * 1000L) return stall()
                rateNs += ns
                sampleCount++
                if (rateNs * 40 > bestNs * 9) finish(bestBytes)
                else if (sampleCount == ceiling / 4 / SMALL) finish(SMALL)
            }
            Phase.SECOND -> {
                if (ns <= 0 || ns >= bytes * 1000L) return stall()
                secondNs = ns
                if (ns <= firstNs * 6) {
                    requestBytes = ceiling
                    phase = Phase.LARGE
                } else {
                    finish(SMALL)
                }
            }
            Phase.LARGE -> {
                if (ns <= 0 || ns.toDouble() / bytes > 2.0 * secondNs / MEDIUM) {
                    finish(MEDIUM)
                } else finish(ceiling)
            }
            Phase.DONE -> Unit
        }
    }

    private fun startMeasurement(ns: Long) {
        firstNs = ns
        if (commandBytes == BATCH && recentCeilingNs > 0) {
            // The last verified WRITE already timed every full portion.
            // Compare fresh smaller portions without paying for the
            // rejected ceiling again. All bytes belong to this WRITE.
            evaluateCeiling(recentCeilingNs)
        } else if (commandBytes == BATCH) {
            // Try the explicit ceiling first. A whole grouped command
            // leaves room for smaller alternatives if this is costly.
            requestBytes = ceiling
            phase = Phase.FULL
        } else {
            requestBytes = MEDIUM
            phase = Phase.SECOND
        }
    }

    private fun evaluateCeiling(ns: Long) {
        secondNs = ns
        if (ns * 2 <= firstNs * (ceiling / SMALL)) return compareSmaller()
        samples = longArrayOf(firstNs, 0L, 0L, 0L, 0L)
        sampleCount = 1
        requestBytes = SMALL
        phase = Phase.CHECK
    }

    private fun compareSmaller() {
        val smallCost = firstNs * (ceiling / SMALL)
        // Compare costs normalized to one ceiling-sized transfer.
        // Prefer fewer calls unless an alternative saves at least 10%.
        bestBytes = if (smallCost * 10 <= secondNs * 9) SMALL else ceiling
        bestNs = if (bestBytes == SMALL) smallCost else secondNs
        requestBytes = ceiling / 4
        phase = Phase.ALTERNATIVE
    }

    private fun stall() {
        stalled = true
        finish(SMALL)
    }

    private fun finish(size: Int) {
        requestBytes = size
        phase = Phase.DONE
    }

    private companion object {
        const val SMALL = 16384
        const val MEDIUM = 65536
        const val BATCH = 2097152
    }
}
