package io.github.gplaider.libusboid

/** Sizes one contiguous data phase. It never controls command completion, offsets or retries. */
internal interface TransferPortions {
    val requestBytes: Int
    fun transferred(bytes: Int, ns: Long)
}

internal interface ReadPortionTrial : TransferPortions {
    val testing: Boolean
    fun verified()
}

/**
 * A separate instance per direction on an explicitly qualified 4 or 8 MiB stream.
 * A trial uses only the next untransferred bytes. It is local to the command until
 * [verified] is called after a valid status and comparison (also a sync for OUT).
 */
internal class LongTransferWindow(private val ceiling: Int, private val output: Boolean) {
    init { require(ceiling == 1048576 || ceiling == 262144 || ceiling == 2097152 || (output && ceiling == 4194304)) }

    private var accepted = State(if (output) MIN else ceiling)
    val selectedBytes: Int get() = accepted.size

    private data class State(
        var size: Int,
        var reference: Long = 0,
        var delay: Long = 0,
        var cooldown: Int = 1,
        var rejected: Long = 0,
        var priorCeilingNs: Long = 0,
        var lastWideNs: Long = 0,
        var deferredNs: Long = 0,
        var recentlyRecovered: Int = 0,
        var stableBytes: Int = 0,
        var sinceSlow: Int = MAX_GAP,
        var previousGap: Int = 0,
        var lastSlowNs: Long = 0,
        var easeIn: Boolean = false,
        var slowOpening: Boolean = false,
        var recoveryBytes: Int = 16 * M,
        var holdRejectedBytes: Int = 0,
        var recheckAfterPause: Boolean = false,
        var isolatedPause: Boolean = false,
        var stableLimitBytes: Int = 0,
        var slowRun: Int = 0,
        var previousNs: Long = 0,
        var first: Boolean = true,
        var intermediateAfter: Int = -1,
        var slowBytes: Int = 0,
    )

    private var smallerFirstRead = false

    /** A timing hint on this connection only. Never raises the qualified ceiling. */
    fun suggestSmallRead() {
        if (!output && ceiling == 2 * M && accepted.first) smallerFirstRead = true
    }

    fun begin(bytes: Int) = Trial(bytes)

    inner class Trial(private val total: Int) : ReadPortionTrial {
        private val hinted = smallerFirstRead && total == 8 * M
        private val next = accepted.copy().also {
            if (hinted) {
                it.size = M / 4
                it.delay = 32L * M
            }
            smallerFirstRead = false
        }
        private var left = total
        private var priorSlow = 0L
        private var challengeNs = 0L
        private var checks = 0
        private var preferCeiling = false
        private var first = output && next.first
        private var intermediate = false
        private var checkLowerGroup = false
        private var openingRead = false
        private var openingWrite = false
        private var openingCost = 0L
        private var directStep = false
        private var startupTrial = false
        private val recentStall = next.sinceSlow < MAX_GAP
        private var spacedTrial = false
        private var openingGap = 0
        private var observedNs = 0L
        private var observedBytes = 0
        private var worstSmallerNs = 0L
        private var paidAtBothSizes = false
        private var steadyCount = 0
        private var steadyNs = 0L
        private var previousSize = 0
        private var requiredSamples = 0
        private var sampleNs = 0L
        private var successes = 0
        private var proposal = 0
        private var evidenceNs = 0L
        private var provisional = next.size
        private var blocked = false
        private var committed = false
        private val full = total >= 2097152

        init {
            require(total > 0 && total % 512 == 0)
            if (full && next.deferredNs > 0 && next.size > MIN) {
                // The preceding command ended just as a slowdown became
                // repeatable. Probe on new data only after its sync and check.
                challengeNs = next.deferredNs
                next.deferredNs = 0
                proposal = smaller(next.size)
            } else if (full && !next.first && next.intermediateAfter == 0 && next.reference > 0 &&
                (next.size == M / 16 || next.size >= M / 4)) {
                // A quick 64 KiB response can indicate a 128 KiB limit. Test
                // that middle size once on fresh data, away from startup.
                next.intermediateAfter = -1
                intermediate = true
                challengeNs = next.reference
                proposal = M / 8
            } else if (full && !next.first && next.size < ceiling && next.delay <= 0 &&
                next.reference in 1 until (next.size * 1000L)) {
                proposal = if (next.easeIn) 4 * MIN else ceiling
                next.easeIn = false
            }
        }

        override val requestBytes: Int get() = if (proposal != 0) proposal else next.size
        // See one completion before filling a new read queue. On the first
        // slow response, drain outstanding requests before submitting more.
        override val testing: Boolean get() = proposal != 0 || blocked || priorSlow > 0 ||
            (!output && next.first && left == total)

        // A pending queue can still contain portions of the prior size. Consume
        // those responses before starting a trial or interpreting its timing.
        override fun transferred(bytes: Int, ns: Long) {
            require(bytes in 1..minOf(ceiling, left))
            left -= bytes
            if (blocked) {
                // Only a consecutive run of timely 16 KiB completions can
                // qualify one larger test in the next verified command.
                if (bytes == MIN && ns in 1L until 1500000L) {
                    steadyCount++
                    steadyNs += ns
                } else if (left > 0 || bytes >= MIN) {
                    steadyCount = 0
                    steadyNs = 0L
                }
                return
            }
            if (!full || ns <= 0) return
            // A short last request is intentional after the small opening
            // transfer. Use a nearly full tail only to corroborate a slowdown.
            val lastOut = output && left == 0 && priorSlow > 0 && proposal == 0 &&
                bytes < next.size && bytes * 8 >= next.size * 7
            if (bytes != requestBytes && !lastOut) return
            // A long but successful transfer is distinct from a failed OUT.
            // Continue on fresh bytes only, in conservative portions. A normal
            // 10 MiB/s stream must still be able to use full 1 MiB requests.
            if (ns >= 100000000L * maxOf(1, bytes / 262144) ||
                (first && ns >= 16384000L && checks != 0)) {
                next.size = MIN
                next.stableLimitBytes = 0
                next.recheckAfterPause = false
                next.recoveryBytes = 16 * M
                next.delay = 8L * M
                next.rejected = 0
                next.reference = 0
                proposal = 0
                evidenceNs = 0
                blocked = true
                return
            }
            // A failed trial can invalidate the comparison baseline without
            // changing what the last completed full request actually cost.
            if (bytes == ceiling) next.lastWideNs = ns
            if (first) {
                if (ns >= 16384000L) {
                    checks++
                    return
                }
                if (checks == 1) {
                    checks++
                    return
                }
                first = false
                next.size = ceiling
                next.reference = 0
                return
            }
            // After the 16 KiB readiness check, a full 4 MiB transfer has
            // too little space for another full sample in this WRITE.
            // When the delay is moderate on a full batch, try 256 KiB
            // directly. A much slower link starts one step below the limit.
            if (output && ceiling == 4 * M && next.first && bytes == ceiling &&
                left in 2 * M until ceiling && next.reference == 0L && ns in 12_000_000L..96_000_000L) {
                openingWrite = true
                challengeNs = ns
                directStep = total == 8 * M && ns <= 20_000_000L
                if (directStep) openingCost = ns
                proposal = if (directStep) M / 4 else M
                return
            }
            // The first wide IN runs alone. A slow opening can justify a
            // smaller trial on new data. Keep severe stalls on the existing
            // conservative path. An entire equal-length sample must win.
            if (!output && !hinted && ceiling == 2 * M && next.first && left == total - bytes &&
                left >= ceiling && ns in 6_000_000L..96_000_000L) {
                openingRead = true
                challengeNs = ns
                proposal = smaller(ceiling)
                return
            }
            if (proposal != 0) {
                inspect(bytes, ns)
                return
            }
            if (evidenceNs > 0 && requiredSamples > 0) {
                checkSmallerPortion(ns)
                return
            }
            if (evidenceNs > 0) {
                // Require more than one successful portion before retaining
                // the new size for another command.
                if (ns * 10 <= evidenceNs * 9 && ++successes >= 2) {
                    provisional = next.size
                    evidenceNs = 0
                }
            }
            if (next.size < ceiling) {
                next.delay -= bytes
                observedNs += ns
                observedBytes += bytes
                // A delay can be tied to the link itself. A
                // smaller portion that costs at least 80% as much per byte
                // is evidence for retesting the limit after verification.
                if (ceiling == (if (output) 4 * M else 2 * M) && ns >= SLOW &&
                    next.size >= M / 4 && next.priorCeilingNs > 0) {
                    if (ns * (ceiling / next.size) >= next.priorCeilingNs * 4 / 5) paidAtBothSizes = true
                    worstSmallerNs = maxOf(worstSmallerNs, ns)
                }
            }
            if (next.recentlyRecovered > 0) next.recentlyRecovered -= bytes
            // A plateau can outlast the cooldown. Reopen the size search
            // only after a sustained run at the full read limit. A fast completion
            // breaks the run.
            if (!output && ceiling == 2 * M && next.size == ceiling && ns >= 8_000_000L) {
                next.slowBytes += bytes
                if (next.slowBytes >= 128 * M) {
                    next.slowBytes = 0
                    next.rejected = 0
                    next.reference = 0
                    next.holdRejectedBytes = 0
                }
            } else next.slowBytes = 0
            val reference = maxOf(next.rejected, next.reference)
            // A slow link can recover into a request-size limit. Do not
            // adopt an expensive first completion as the new normal on a
            // sharp speed-up. Require another costly portion before trying
            // a smaller size. No portion is resent.
            if (next.size == ceiling && next.holdRejectedBytes <= 0 && priorSlow == 0L &&
                ns >= SLOW && reference >= 2 * ns) {
                next.rejected = 0
                next.reference = 0
                priorSlow = ns
                return
            }
            if (next.size == ceiling && next.stableLimitBytes > 0) {
                next.stableLimitBytes -= bytes
                next.reference = if (reference <= 0) ns else minOf(reference, ns)
                if (ns >= SLOW) {
                    if (!next.isolatedPause &&
                        maxOf(ns, next.previousNs) * 10 > minOf(ns, next.previousNs) * 14) {
                        next.slowRun = 0
                    }
                    next.slowRun++
                } else next.slowRun = 0
                next.previousNs = ns
                // After a successful larger trial, ignore individual pauses
                // for a bounded amount of data. Three expensive completions,
                // four of similar cost on a variable link, or a long stall
                // return immediately to ordinary sizing on fresh bytes.
                val needed = if (next.isolatedPause) 3 else 4
                if (next.slowRun >= needed || ns >= 48_000_000L) next.stableLimitBytes = 0
                priorSlow = if (ns >= SLOW) ns else 0L
                if (next.stableLimitBytes > 0) return
            }
            val expensive = ns >= (if (bytes >= M) SLOW else SLOW * 4 / 5) &&
                (reference == 0L || ns * 2 >= reference * 3)
            if (next.holdRejectedBytes > 0) next.holdRejectedBytes -= bytes
            // A first slow OUT may be a scheduling pause. A slow quarter-size
            // request is useful evidence of a plateau. A fast one still needs
            // confirmation at the original size before any lasting change.
            startupTrial = output && next.size == ceiling && reference == 0L &&
                priorSlow == 0L && left >= ceiling
            val repeating = next.recentlyRecovered > 0 && next.size == ceiling && ns >= SLOW
            val spaced = spacedCost(bytes, ns, expensive, repeating, reference)
            if (expensive && next.size > MIN && (priorSlow > 0 || repeating || startupTrial || spaced > 0)) {
                if (left >= smaller(next.size)) {
                    spacedTrial = spaced > 0
                    challengeNs = when {
                        spacedTrial -> spaced
                        priorSlow > 0 -> minOf(priorSlow, ns)
                        else -> ns
                    }
                    proposal = smaller(next.size)
                } else if (next.size > M && spaced > 0 && evidenceNs == 0L) {
                    next.deferredNs = spaced
                } else if (priorSlow > 0 && evidenceNs == 0L) {
                    next.deferredNs = minOf(priorSlow, ns)
                }
                priorSlow = 0
            } else {
                priorSlow = if (expensive) ns else 0L
                if (!expensive) {
                    if (next.holdRejectedBytes <= 0 && next.rejected > 0 && ns * 2 < next.rejected) {
                        next.rejected = 0
                    }
                    next.reference = if (next.reference == 0L || next.reference > ns * 2) ns
                        else (next.reference * 7 + ns) / 8
                }
            }
        }

        // Repeated isolated pauses can dominate a fast link. Spread the
        // smaller of the last two penalties over the whole interval.
        // After startup require a recent stall from a verified command
        // and three events with similar gaps.
        private fun spacedCost(bytes: Int, ns: Long, expensive: Boolean, repeating: Boolean, reference: Long): Long {
            if (bytes < M || next.size != bytes) return 0L
            val gap = next.sinceSlow + 1
            if (!expensive) {
                next.sinceSlow = minOf(MAX_GAP, gap)
                return 0L
            }
            val previous = next.lastSlowNs
            val prior = next.previousGap
            next.previousGap = if (gap in 2..MAX_GAP) gap else 0
            next.lastSlowNs = ns
            next.sinceSlow = 0
            // A second delay like the one at the opening of the stream
            // can justify a short trial. Spread it over the whole interval.
            // Require the full smaller window to win and recheck early.
            val opening = next.slowOpening
            next.slowOpening = next.first && reference == 0L && left >= total - bytes - MIN
            val openingPair = opening && gap in (if (bytes > M) 2 else 3)..MAX_GAP && reference > 0L &&
                priorSlow == 0L && !repeating && minOf(ns, previous) >= reference * 2 &&
                maxOf(ns, previous) * 10 <= minOf(ns, previous) * 11
            openingGap = if (openingPair) gap else 0
            if (openingPair) return reference + (minOf(ns, previous) - reference) / gap
            if (bytes > M && gap in 2..MAX_GAP && reference > 0 && priorSlow==0L &&
                !repeating && minOf(ns,previous) > reference*2) {
                return reference + (minOf(ns,previous) - reference) / gap
            }
            if (!recentStall || prior == 0 || next.previousGap == 0 ||
                2 * kotlin.math.abs(gap - prior) > minOf(gap, prior) ||
                priorSlow > 0 || repeating || reference <= 0 || previous <= reference) {
                return 0L
            }
            return reference + (minOf(ns, previous) - reference) / gap
        }

        private fun inspect(bytes: Int, ns: Long) {
            val old = next.size
            proposal = 0
            priorSlow = 0
            if (checkLowerGroup) {
                checkLowerGroup = false
                check(!output && old == 2 * M && bytes == M / 16)
                // One isolated read pays dispatch time. Let this first
                // sample start a comparison, never decide it on its own.
                // select() charges it to all 32 samples over the same 2 MiB.
                val projected = ns * (old / bytes)
                if (ns < SLOW / 2 && projected * 10 <= challengeNs * 18) {
                    next.priorCeilingNs = challengeNs
                    select(bytes, ns, challengeNs / (old / bytes))
                    next.delay = 16L * M
                    next.cooldown = 1
                }
                return
            }
            if (intermediate) {
                intermediate = false
                if (bytes > old) {
                    val expected = next.reference * (bytes / old)
                    // The first read is isolated. Let a quick response pay
                    // for submission. A further completion on the regular
                    // queue must still beat two small reads by 10%.
                    val margin = if (ns < SLOW / 2) 12 else 9
                    if (ns * 10 <= expected * margin) select(bytes, ns, expected)
                    else if (ns >= SLOW && old == M / 16 && !output) {
                        // A costly failed 128 KiB probe also argues against
                        // immediately paying for a new 2 MiB submission.
                        next.delay = maxOf(next.delay, 16L * M)
                    }
                    return
                }
                if (ns * (old / bytes) * 10 > challengeNs * 9) {
                    // The 128 KiB tier hit a comparable delay. Only start a
                    // lower trial with enough fresh bytes to finish it.
                    if (!output && old == 2 * M && left >= old &&
                        ns >= SLOW && ns * 2 >= challengeNs) {
                        checkLowerGroup = true
                        proposal = M / 16
                    }
                    return
                }
            }
            if (bytes > old) {
                val afterPause = next.recheckAfterPause
                next.recheckAfterPause = false
                next.priorCeilingNs = ns
                val expected = next.reference * (bytes / old)
                // One isolated large read pays submission latency that
                // can overlap on a busy queue. At maximum backoff,
                // let a fast 2 MiB read try a second sample before deciding.
                // If the smaller requests also stalled, the delay may have
                // come from the device waking up. Accept a modest gain on
                // two full responses. Otherwise keep the 10% margin.
                val allowance = when {
                    afterPause && old >= M / 4 && bytes == ceiling -> 98
                    !output && bytes == 2 * M && ns < SLOW &&
                        old <= M / 2 && next.cooldown >= 8 -> 120
                    else -> 90
                }
                if (expected > 0 && ns * 100 <= expected * allowance) {
                    next.recentlyRecovered = next.recoveryBytes
                    next.recoveryBytes = 16 * M
                    if (afterPause && bytes == ceiling) {
                        next.stableLimitBytes = 256 * M
                        next.slowRun = 0
                        next.recentlyRecovered = 0
                    }
                    select(bytes, ns, expected * allowance / 90)
                    if (preferCeiling) next.rejected = ns
                } else {
                    next.cooldown = (next.cooldown * 2).coerceAtMost(8)
                    // When the ceiling costs at least twice the observed
                    // smaller group, avoid repeatedly incurring the same delay.
                    // A rate change can still reopen it after verification.
                    val interval = when {
                        ceiling >= 2 * M && old >= M / 4 && ns >= 2 * expected -> 48L
                        old >= ceiling / 4 -> 24L
                        else -> 12L
                    }
                    next.delay = next.cooldown * interval * M
                }
                preferCeiling = false
                return
            }
            if (old == ceiling) next.priorCeilingNs = challengeNs
            val projected = ns * (old / bytes)
            if (!output && ceiling == 2 * M && old >= M / 4 && bytes == M / 16 &&
                ns < SLOW / 2 && left >= M / 8 && projected * 10 <= challengeNs * 18) {
                // A full 8 MiB batch at 128 KiB could save 64 submissions.
                // When that many small completions already cost at least
                // one wide request, test the missing tier at the next
                // verified boundary. A quick 64 KiB tier can wait longer.
                val early = old == ceiling && projected * 2 >= challengeNs
                next.intermediateAfter = if (early) 0 else 96 * M
                if (early && projected * 10 > challengeNs * 9) {
                    openingRead = false
                    next.rejected = challengeNs
                    next.reference = challengeNs
                    return
                }
            }
            if (openingWrite && directStep && bytes == M / 4 &&
                ns * DIRECT_GAIN >= challengeNs && ns * 2 < challengeNs) {
                // A direct step needs more than 2.5x the throughput. An
                // intermediate saving still warrants trying 1 MiB. If even
                // 256 KiB stalled, continue down the usual size sequence.
                directStep = false
                proposal = M
                return
            }
            if (openingWrite && bytes == M) {
                openingCost = ns
                // Approximately proportional service is weak evidence for
                // changing size. Reconsider on the next verified command.
                if (ns >= SLOW && ns * 8 >= challengeNs && ns * 2 < challengeNs) {
                    next.deferredNs = challengeNs
                    openingWrite = false
                    return
                }
            }
            if (startupTrial) {
                startupTrial = false
                if (projected * 4 < challengeNs * 7 || ns < SLOW / 2) {
                    priorSlow = challengeNs
                    return
                }
            }
            if (spacedTrial && projected * 10 > challengeNs * 9) {
                priorSlow = next.lastSlowNs
                spacedTrial = false
                return
            }
            if (old < ceiling && next.priorCeilingNs > 0 && left >= ceiling &&
                minOf(projected, challengeNs) * (ceiling / old) >= next.priorCeilingNs) {
                // All smaller sizes can hit the same delay when the bottleneck
                // moves again. Compare the ceiling on one fresh request instead
                // of blindly descending to the smallest possible size.
                proposal = ceiling
                next.reference = challengeNs
                preferCeiling = true
                next.priorCeilingNs = 0
            } else if (projected * 10 <= challengeNs * 9) {
                val hasHistory = next.reference > 0
                select(bytes, ns, challengeNs / (old / bytes))
                if (openingWrite && old == ceiling) {
                    // Compare cost per byte over every remaining whole sample.
                    // The 16 KiB opening leaves less than half of this command.
                    requiredSamples = minOf(requiredSamples, 1 + left / bytes)
                }
                scheduleProbe(old, bytes, ns, projected, hasHistory)
                // A second expensive full request can dominate a short
                // write. Wait two pages after a costly first sample or a
                // direct reduction. Retest sooner on a moderate slowdown.
                if (openingWrite) {
                    // Two almost equal delays at 4 MiB and 1 MiB also
                    // support a fixed charge on both of those sizes.
                    val similar = bytes == M / 4 && challengeNs <= 20_000_000L &&
                        minOf(openingCost, challengeNs) * 10 >= 9 * maxOf(openingCost, challengeNs)
                    next.delay = if (directStep || challengeNs >= 24_000_000L || similar) 16L * M else 8L * M
                }
                // A device waking up can pause near the start of both the
                // first and second pages. After just one step down, observe
                // a full page of fresh bytes before trying the ceiling again.
                // A deeper reduction keeps the longer waiting interval.
                if (openingRead) {
                    next.delay = if (bytes == M / 2) 8L * M else 16L * M
                    openingRead = false
                }
                if (spacedTrial) {
                    // Two similar pauses beginning at startup support a
                    // short trial. A verified periodic history is stronger.
                    next.delay = if (openingGap > 0) 16L * M else 112L * M
                    if (openingGap > 0) next.recoveryBytes = openingGap * M
                }
                spacedTrial = false
            } else if (bytes > MIN && left >= smaller(bytes) &&
                ((ceiling >= 2 * M && old >= M && bytes >= M / 4 && ns >= 2 * SLOW) ||
                    projected * 4 >= challengeNs * 7 || (old > M && ns >= 12000000L &&
                    projected * 10 >= challengeNs * 11)) && ns >= SLOW / 2) {
                // Similar delays at two sizes can indicate a fixed penalty.
                // A still-expensive wide request may also hide a lower cutoff.
                // Test on fresh bytes only, comparing the full original cost.
                proposal = smaller(bytes)
            } else {
                openingRead = false
                next.rejected = challengeNs
                // When even the smallest request lost, avoid paying the
                // entire search cost again at every similar interruption.
                if (old == ceiling && bytes == MIN) next.holdRejectedBytes = 64 * M
                next.reference = challengeNs
            }
        }

        // On a 2 MiB queue include 256 KiB without losing the 32 KiB
        // option below it. Other ceilings keep their existing steps.
        private fun smaller(bytes: Int): Int =
            if (ceiling == 2 * M && (bytes == M / 2 || bytes == 4 * MIN)) bytes / 2 else maxOf(MIN, bytes / 4)

        private fun scheduleProbe(old: Int, bytes: Int, ns: Long, projected: Long, hasHistory: Boolean) {
            val cost = (challengeNs - projected).coerceAtLeast(1)
            val amortized = (cost * 10 / ns * bytes).coerceIn(12L * M, 48L * M)
            val relapse = next.recentlyRecovered > 0
            val nearCeiling = bytes >= ceiling / 4
            next.cooldown = if (relapse && bytes != MIN) 2 else 1
            next.delay = when {
                // An expensive small tier at the very end of a command cannot
                // challenge the ceiling until the next verified command.
                bytes == MIN && left < ceiling && next.priorCeilingNs > 0 &&
                    ns * (ceiling / bytes) >= next.priorCeilingNs -> 0L
                relapse && bytes == MIN -> 12L * M
                relapse && nearCeiling -> 80L * M
                relapse -> 48L * M
                // When a single larger portion costs several times as much as the
                // complete smaller group, budget the next challenge against
                // the observed bytes per unit time. The verified cost guard
                // below can still reopen it earlier if this rate changes.
                nearCeiling && next.first && challengeNs >= projected * 4 ->
                    (challengeNs / ns * bytes * 8).coerceIn(40L * M, 96L * M)
                // Two established batches make an isolated pair of stalls
                // worth rechecking sooner than a repeated startup penalty.
                hasHistory && old == ceiling && next.stableBytes >= 16 * M -> 6L * M
                else -> amortized
            }
        }

        // Compare the same amount of data in both alternatives. A cheap
        // first slice followed by slow slices can be an effect of coarse
        // timing. Count every sample, including the slow ones.
        private fun checkSmallerPortion(ns: Long) {
            sampleNs += ns
            if (++successes < requiredSamples) return
            if (sampleNs * 10 <= evidenceNs * successes * 9) {
                provisional = next.size
                next.reference = sampleNs / successes
                // A qualified reduction can still be expensive. Check the next
                // tier against the faster sample, never against the old price.
                if (ceiling >= 2 * M && next.size >= M / 4 && left >= next.size &&
                    next.reference >= SLOW && proposal == 0) {
                    challengeNs = next.reference
                    proposal = smaller(next.size)
                }
            } else {
                val baseline = evidenceNs * (previousSize / next.size)
                restore(previousSize)
                next.rejected = baseline
                next.reference = baseline
            }
            evidenceNs = 0
        }

        private fun select(size: Int, ns: Long, previous: Long) {
            next.sinceSlow = MAX_GAP
            next.previousGap = 0
            next.lastSlowNs = 0
            next.slowOpening = false
            next.recoveryBytes = 16 * M
            observedNs = 0L
            observedBytes = 0
            next.recheckAfterPause = false
            paidAtBothSizes = false
            worstSmallerNs = 0L
            previousSize = next.size
            requiredSamples = if (previousSize > size) previousSize / size else 0
            sampleNs = ns
            next.size = size
            next.holdRejectedBytes = 0
            next.reference = ns
            next.rejected = 0
            evidenceNs = previous
            successes = 1
        }

        private fun restore(size: Int) {
            // Timings for a discarded size cannot suppress trials at the
            // restored size. This matters when only one large portion fit.
            next.size = size
            next.rejected = 0
            next.reference = 0
            next.priorCeilingNs = 0
            next.recentlyRecovered = 0
            next.stableLimitBytes = 0
            next.recheckAfterPause = false
            next.cooldown = 1
            next.deferredNs = 0
            next.holdRejectedBytes = 0
            next.delay = 0
            next.recoveryBytes = 16 * M
        }

        /**
         * A series of fresh 256 KiB transfers confirmed a large improvement.
         * A direct step must sustain over 2.5x the throughput. Otherwise require
         * comparable stalls at both 4 MiB and 1 MiB. This hint can only
         * lower the initial read size. It is never evidence of write success.
         */
        fun suggestsSmallRead(): Boolean {
            if (!output || !next.first || left != 0 || blocked || !openingWrite || next.size != M / 4 ||
                evidenceNs != 0L || next.reference <= 0L) return false
            val factor = if (directStep) DIRECT_GAIN else 20
            return minOf(openingCost, challengeNs) * 2 >= maxOf(openingCost, challengeNs) &&
                next.reference * factor < openingCost
        }

        override fun verified() {
            check(left == 0 && !committed)
            committed = true
            if (!full) return
            if (evidenceNs != 0L && provisional != next.size) {
                // A last-portion trial was too short to confirm the choice.
                restore(if (next.first && provisional == MIN) ceiling else provisional)
            }
            if (blocked && steadyCount >= 8 && next.size == MIN) {
                next.delay = 0
                next.reference = steadyNs / steadyCount
                next.easeIn = true
            }
            // A hint from OUT can be wrong for IN. If the first read fell
            // below the hinted size and would spend 12 ms or more per full
            // request, allow a larger trial on the next verified command.
            if (hinted && next.first && !blocked && evidenceNs == 0L && next.size < M / 4 &&
                next.reference * (ceiling / next.size) >= 12_000_000L) {
                next.delay = 0
            }
            if (!blocked && next.size >= M / 4 && next.size < ceiling && evidenceNs == 0L &&
                next.reference > 0 && next.priorCeilingNs > 0 && next.cooldown == 1 && paidAtBothSizes) {
                // A large fraction of the absolute delay survived a smaller
                // request. A future series of stalls may still be a new cap.
                next.isolatedPause = worstSmallerNs * 100 >= next.priorCeilingNs * 40
                next.delay = 0
                next.recheckAfterPause = true
            }
            if (next.size < ceiling && !blocked && evidenceNs == 0L &&
                next.delay > 0 && shouldRecheckCeiling()) {
                next.delay = 0
            }
            next.stableBytes = if (next.size == ceiling) minOf(64 * M, next.stableBytes + total) else 0
            if (next.intermediateAfter >= 0) {
                next.intermediateAfter = when {
                    blocked || next.size < M / 16 || next.size == M / 8 -> -1
                    else -> maxOf(0, next.intermediateAfter - total)
                }
            }
            next.first = false
            accepted = next
        }

        // A late reduction may leave less than 4 MiB before verification.
        // Eight full portions still give a useful measurement in the wide
        // stream. Reopen on new data only, never in the command just tested.
        private fun shouldRecheckCeiling(): Boolean {
            val minimum = if (ceiling == 2 * M) minOf(4 * M, 8 * next.size) else 4 * M
            if (observedBytes < minimum) return false
            val cost = observedNs * 10 / observedBytes
            if (next.priorCeilingNs > 0) return cost >= next.priorCeilingNs * 8 / ceiling

            // With only a single full read as a reference, require a 20%
            // loss at 64 KiB or below. Respect backoff after a failed probe.
            return !output && ceiling == 2 * M && next.size <= 4 * MIN &&
                next.cooldown == 1 && next.lastWideNs > 0 && cost >= next.lastWideNs * 12 / ceiling
        }
    }

    private companion object {
        const val MAX_GAP = 20
        const val M = 1048576
        const val MIN = 16384
        const val DIRECT_GAIN = 5 * 16 / 2
        const val SLOW = 2500000L
    }
}
