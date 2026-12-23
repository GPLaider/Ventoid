package io.github.gplaider.libusboid

/**
 * Only full 2 MiB windows with exact data and a valid CSW count. Test a new
 * request size on one leading portion of a real command. A promising size
 * must also win on the full command before it can affect subsequent reads.
 */
internal class QueuedReadWindow(private val ceiling: Int) {
    private var referenceNs = 0L
    private var firstSlow = 0L
    private var initial = true
    private var retryIn = 0
    private var retryInterval = 4
    private var declinedNs = 0L
    private var settled = 0
    var prefix = 0
        private set
    var selectedBytes = ceiling
        private set

    // Collect a new sample only at the qualified 1 MiB limit. Preserve the
    // normal back-off after a smaller request already lost a fair comparison.
    val watchLarge: Boolean
        get() = selectedBytes == BATCH / 2 && prefix == 0 && declinedNs == 0L

    /** Pure prediction within this single command. Does not change session state. */
    fun remainder(prefixNs: Long, candidate: Int = prefix, baselineNs: Long = referenceNs): Int {
        if (candidate == 0 || prefixNs <= 0) return selectedBytes
        // A prefix has no overlap. The rest of the batch can exploit queue depth.
        val projected = prefixNs.toDouble() * (BATCH / candidate)
        return if (projected < baselineNs * 1.10) candidate else selectedBytes
    }

    /** A long read can contain both sides of a size trial. Only commit after its CSW. */
    fun verifiedTrial(baselineNs: Long, trialNs: Long, prefixNs: Long) {
        check(watchLarge)
        if (baselineNs <= 0 || trialNs <= 0 || prefixNs <= 0) return
        initial = false
        referenceNs = baselineNs
        prefix = selectedBytes / 4
        verified(trialNs, prefixNs, longRead = true)
    }

    fun verified(
        ns: Long, prefixNs: Long, repeated: Boolean = false, sampled: Boolean = false,
        longRead: Boolean = false,
    ) {
        if (ns <= 0L) return
        if (prefix != 0) {
            val up = prefix > selectedBytes
            val won = remainder(prefixNs) == prefix && ns < referenceNs * (if (up) 1.05 else 0.90)
            if (won) {
                selectedBytes = prefix
                retryInterval = 4
                retryIn = if (selectedBytes == ceiling) 0 else retryInterval
                declinedNs = 0
            } else if (up) {
                retryInterval = minOf(64, retryInterval * 2)
                retryIn = retryInterval
            } else if (prefix > MIN && referenceNs >= (BATCH / prefix) * 500_000L &&
                prefixNs > 0 && !followsByteRate(prefixNs.toDouble() * (BATCH / prefix), referenceNs)) {
                prefix /= 4
                return
            } else {
                declinedNs = referenceNs
            }
            prefix = 0
            // A long comparison might span two rates. Before keeping a new
            // lower cap for several more long commands, recheck it once.
            if (won && !up && longRead && selectedBytes < ceiling) {
                referenceNs = ns
                retryIn = 0
                prefix = ceiling
            }
            firstSlow = 0
            settled = 0
            return
        }

        val start = initial
        initial = false
        // A failed upward probe costs just one large portion. Back off on repeated losses.
        if (retryIn > 0 && --retryIn == 0) {
            referenceNs = ns
            prefix = ceiling
            return
        }
        if (selectedBytes == MIN) return

        // Avoid exploring below the ceiling on fast links. Require a repeat
        // unless even the very first full command takes twice the slow budget.
        val budget = maxOf(5_000_000L, BATCH / selectedBytes * 1_500_000L)
        if (ns < budget) {
            firstSlow = 0
            declinedNs = 0
            return
        }
        if (declinedNs > 0 && ns < declinedNs * 2.0 && ++settled < 64) return
        // With per-request evidence a single scheduler pause at startup
        // must not look like two slow requests, even if the pause is long.
        val strongInitial = !sampled && start && ns >= budget * 2
        if (firstSlow == 0L && !repeated && !strongInitial) {
            firstSlow = ns
        } else {
            referenceNs = if (firstSlow > 0) minOf(ns, firstSlow) else ns
            firstSlow = 0
            prefix = selectedBytes / 4
        }
    }

    private companion object {
        const val BATCH = 2097152
        const val MIN = 16384
    }
}
