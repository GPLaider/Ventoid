package io.github.gplaider.libusboid

/**
 * One instance per open device. Only successful, full-sized SCSI commands
 * contribute samples. Failed commands must never be retried by this controller.
 */
internal class AdaptiveWriteWindow(
    blockBytes: Int,
    outLimit: Int,
    private val batched: Boolean = false,
    private val qualified: Boolean = false,
    private val grouped: Boolean = false,
) {
    private val sizes = if (qualified) {
        intArrayOf(4096, 16384, 65536, 262144, 1048576).filter { it <= outLimit }
    } else intArrayOf(4096, 16384, 65536).filter { it <= outLimit }
    private val minimum = blockBytes
    private var level = if (qualified) 1 else 0
    private val samples = LongArray(5)
    private var count = 0
    private var baseline = 0.0
    private var trial = false
    // Remember each rejected size independently until it wins a fresh trial.
    private val penalties = IntArray(sizes.size)
    private val waitWindows = IntArray(sizes.size)
    private var severeSamples = 0
    private var fresh = qualified
    private var awaitingVerification = false
    private var trackingGroup = false
    private var challenge = false
    private var recentCeilingNs = 0L
    private var retryAfter = 0
    private var cooldown = 1
    private var mixedBaseline = false

    fun initialProbe(available: Int, packetSize: Int): QualifiedProbe? {
        if (!fresh || available < sizes.last() || packetSize <= 0 || 16384 % packetSize != 0) return null
        if (trackingGroup && available < BATCH) return null
        val bytes = if (grouped) minOf(BATCH, available) else sizes.last()
        return QualifiedProbe(sizes.last(), bytes, compareAlternative = challenge ||
            (trackingGroup && level < sizes.lastIndex), recentCeilingNs = recentCeilingNs)
    }

    // A steady 10 MiB/s device needs 200 ms for a 2 MiB command. Preserve the 100 ms
    // threshold for short requests and scale only the grouped command allowance.
    private fun stallNs(bytes: Int): Long =
        if (grouped) maxOf(100_000_000L, bytes * 100_000_000L / 262144) else 100_000_000L

    fun acknowledged(probe: QualifiedProbe, elapsedNs: Long) {
        fresh = false
        level = sizes.indexOf(probe.requestBytes)
        if (elapsedNs >= stallNs(probe.commandBytes) || elapsedNs >= probe.commandBytes * 1000L) {
            level = 0
            backOff()
            return
        }
        baseline = elapsedNs.coerceAtLeast(1).toDouble() / probe.commandBytes
        trackingGroup = grouped && probe.commandBytes == BATCH && !probe.stalled
        val confirmedSlow = recentCeilingNs != 0L
        recentCeilingNs = 0L
        challenge = false
        if (trackingGroup) {
            mixedBaseline = true
            severeSamples = 0
            if (level == sizes.lastIndex) {
                retryAfter = 0
                cooldown = 1
            } else {
                // One quick recheck for jitter. Repeated losses cost fewer probes.
                // A trial based on several slow portions already has independent
                // samples. Give the new winner a few batches before going back up.
                retryAfter = when {
                    // Two expensive tiers and the median of three smaller
                    // portions provide stronger evidence than a single probe.
                    probe.confirmedAlternative -> maxOf(12, cooldown)
                    confirmedSlow -> maxOf(6, cooldown)
                    else -> cooldown
                }
                // Confirm a first loss promptly, then avoid repeating expensive
                // requests on every few writes when a smaller size keeps winning.
                cooldown = if (cooldown == 1) 6 else (cooldown * 2).coerceAtMost(32)
            }
        } else if (level < sizes.lastIndex) {
            penalties[level + 1] = 128
            waitWindows[level + 1] = 128
        }
    }

    // Only after sync and byte-for-byte comparison. Never repeat an LBA or inject test data.
    fun batchVerified() {
        if (!trackingGroup) return
        if (retryAfter > 0 && --retryAfter == 0) awaitingVerification = true
        if (!awaitingVerification) return
        awaitingVerification = false
        fresh = true
    }

    // Slower full commands do not by themselves establish that smaller USB
    // requests will be faster. Compare new data on the next verified boundary.
    private fun observeGroup(cost: Double, fastestOutNs: Long) {
        // A qualifying command can contain one very expensive rejected size.
        // A faster first uniform batch is expected, not proof of recovery.
        if (mixedBaseline) {
            mixedBaseline = false
            if (cost < baseline) baseline = cost
        }
        if (cost > baseline * 2.0) {
            // Even the quickest of two or more full portions was much slower
            // than normal. Schedule a trial after sync and verified readback.
            // A one-off scheduler pause still needs a second slow command.
            val repeated = fastestOutNs > requestBytes * baseline * 1.75
            if (repeated || ++severeSamples >= 2) {
                challenge = true
                // Remember the fastest portion, excluding CBW, CSW and any single
                // outlier. Only a verified batch can enable the following trial.
                recentCeilingNs = if (repeated && level == sizes.lastIndex &&
                    fastestOutNs in 1..99999999L) fastestOutNs else 0L
                awaitingVerification = true
            }
            return
        }
        severeSamples = 0
        if (level < sizes.lastIndex && cost < baseline * 0.55) awaitingVerification = true
        baseline = (3 * baseline + cost) / 4
    }

    // Keep probes small. Only group requests after a successful size trial.
    val commandBytes: Int get() = if (batched && level > 0 && !trial && baseline > 0.0) {
        if (trackingGroup || (grouped && level == sizes.lastIndex)) BATCH else maxOf(256 * 1024, requestBytes)
    } else maxOf(minimum, sizes[level])
    val requestBytes: Int get() = sizes[level]

    init {
        require(!qualified || (batched && outLimit in listOf(262144, 1048576)))
        require(sizes.isNotEmpty()) { "Adaptive writes require at least 4096-byte OUT support" }
    }

    fun completed(bytes: Int, elapsedNs: Long, fastestOutNs: Long = 0L) {
        fresh = false
        if (elapsedNs <= 0) return
        // A long successful stall deserves immediate backoff, even on a tail.
        if (elapsedNs >= stallNs(bytes)) {
            backOff()
            return
        }
        if (bytes != commandBytes) return
        if (trackingGroup) {
            observeGroup(elapsedNs.toDouble() / bytes, fastestOutNs)
            return
        }
        // The opt-in batch path probes with one real command before grouping.
        // Never send multiple large OUTs when even the first one stalled.
        if (baseline > 0 && elapsedNs > baseline * bytes * 2) {
            if ((batched && trial) || ((trial || batched) && ++severeSamples >= 2)) {
                backOff(severe = true)
                return
            }
        }
        samples[count++] = elapsedNs
        val probing = batched && (trial || baseline == 0.0)
        if (!probing && count < samples.size) return
        count = 0
        severeSamples = 0
        if (!probing) samples.sort()
        val cost = samples[if (probing) 0 else 2].toDouble() / bytes
        // About 1 MiB/s or slower. Stay conservative on a constrained bus.
        if (cost >= 1000.0 || (trial && cost > baseline * 0.90) ||
            (!trial && baseline > 0 && cost > baseline * 1.75)
        ) {
            backOff()
            return
        }
        // Track changes without letting a single noisy sample move the reference.
        baseline = if (trial || baseline == 0.0) cost else (3 * baseline + cost) / 4
        if (trial) penalties[level] = 0
        trial = false
        if (level == sizes.lastIndex) return
        if (waitWindows[level + 1] > 0) {
            // Preserve the cooldown in bytes when grouping multiple OUT requests.
            val elapsedWindows = if (batched) bytes / requestBytes else 1
            waitWindows[level + 1] = maxOf(0, waitWindows[level + 1] - elapsedWindows)
        } else {
            level++
            trial = true
        }
    }

    private fun backOff(severe: Boolean = false) {
        trackingGroup = false
        mixedBaseline = false
        challenge = false
        recentCeilingNs = 0L
        awaitingVerification = false
        retryAfter = 0
        if (level > 0) {
            val minimumWait = if (severe) 128 else 4
            penalties[level] = (penalties[level] * 2).coerceIn(minimumWait, 512)
            waitWindows[level] = penalties[level]
            level--
        } else if (sizes.size > 1) {
            waitWindows[1] = maxOf(waitWindows[1], 4)
        }
        count = 0
        baseline = 0.0
        severeSamples = 0
        trial = false
    }

    private companion object { const val BATCH = 2097152 }
}
