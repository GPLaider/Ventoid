package io.github.gplaider.libusboid

private const val FLOOR_SIZE = 16 * 1024
private const val HINT_SIZE = 64 * 1024
private const val MAX_SIZE = 2048 * 1024
private const val SLOW_NS = 1_550_000L
private const val FLOOR_SLOW_NS = 2_000_000L
private const val CLIFF_RATIO = 1.55
private const val SLOW_RATIO = 1.6
private const val PROVISIONAL_HOLD = 1L * 1024 * 1024
private const val FIRST_HOLD = 50L * 1024 * 1024
private const val SECOND_HOLD = 156L * 1024 * 1024
private const val ANCHOR_HOLD = 145L * 1024 * 1024
private const val RECENT_BYTES = 90L * 1024 * 1024
private const val UP = 0
private const val STEADY = 1
private const val HOLD = 2
private const val PROBE16 = 3
private const val SAMPLE = 4
private const val SAMPLE_AGAIN = 5

private fun upSize(size: Int): Int =
    if (size == FLOOR_SIZE) HINT_SIZE else if (size < MAX_SIZE) size * 2 else MAX_SIZE

// A wider read is rejected when it is genuinely slow and clearly worse per byte.
private fun cliff(big: Int, bigNs: Long, small: Int, smallNs: Long): Boolean =
    big > small && smallNs > 0L && bigNs >= SLOW_NS &&
        bigNs.toDouble() * small.toDouble() >= CLIFF_RATIO * smallNs.toDouble() * big.toDouble()

private fun addBytes(a: Long, b: Long): Long =
    if (a > Long.MAX_VALUE - b) Long.MAX_VALUE else a + b

// Timing: slow means >=1.55ms and >=1.6x the clean baseline; a wider rung is rejected only
// by cliff(). Holds are ~50MiB first, ~156MiB repeated, and ~145MiB for anchor fallback.
// Anchor: smallest reliable 64/128/256KiB width from a hold recovery; it ages only while
// promoted above it and expires after ~90MiB, so a confirmed slowdown soon after promotion
// can return directly to the proven width instead of re-climbing the ladder.
private class State(
    var selected: Int = MAX_SIZE,
    var request: Int = HINT_SIZE,
    var testing: Boolean = true,
    var mode: Int = UP,
    var refSize: Int = 0,
    var refNs: Long = 0L,
    var baseNs: Long = 0L,
    var rejects: Int = 0,
    var holdBytes: Long = 0L,
    var holdDone: Long = 0L,
    var slowCount: Int = 0,
    var c64: Int = 0,
    var anchorSize: Int = 0,
    var anchorAge: Long = 0L,
    var probeFrom: Int = 0,
) {
    fun copy(): State = State(selected, request, testing, mode, refSize, refNs, baseNs,
        rejects, holdBytes, holdDone, slowCount, c64, anchorSize, anchorAge, probeFrom)

    fun observe(bytes: Int, ns: Long) {
        if (anchorSize != 0 && selected > anchorSize) {
            anchorAge = addBytes(anchorAge, bytes.toLong())
            if (anchorAge > RECENT_BYTES) {
                anchorSize = 0
                anchorAge = 0L
            }
        }
        when (mode) {
            UP -> when {
                refSize == 0 -> start64(ns)
                refSize == FLOOR_SIZE -> retry64(ns)
                else -> climb(ns)
            }
            STEADY -> steady(ns)
            HOLD -> hold(bytes, ns)
            SAMPLE -> sample(ns)
            SAMPLE_AGAIN -> sampleAgain(ns)
            else -> probe16(ns)
        }
    }

    private fun noteClean(ns: Long) {
        if (baseNs <= 0L || ns < baseNs) baseNs = ns
        else baseNs += (ns - baseNs) / 4
    }

    private fun isSlow(ns: Long): Boolean = ns >= SLOW_NS && baseNs > 0L &&
        ns.toDouble() >= SLOW_RATIO * baseNs.toDouble()

    private fun holdFor(rejects: Int): Long = if (rejects <= 1) FIRST_HOLD else SECOND_HOLD

    private fun rememberAnchor(size: Int) {
        if (size != HINT_SIZE && size != 2 * HINT_SIZE && size != 4 * HINT_SIZE) return
        if (anchorSize == 0 || anchorSize > size) {
            anchorSize = size
            anchorAge = 0L
        }
    }

    private fun resetLadder() {
        selected = HINT_SIZE
        refSize = 0
        refNs = 0L
        rejects = 0
        holdBytes = 0L
        holdDone = 0L
        slowCount = 0
        c64 = 0
        anchorSize = 0
        anchorAge = 0L
        probeFrom = 0
        mode = UP
        request = HINT_SIZE
        testing = true
    }

    private fun acceptRung(size: Int, ns: Long) {
        selected = size
        refSize = size
        refNs = ns
        baseNs = ns
        slowCount = 0
        c64 = 0
        rejects = 0
        holdBytes = 0L
        holdDone = 0L
        probeFrom = 0
        if (size >= MAX_SIZE) {
            selected = MAX_SIZE
            request = MAX_SIZE
            testing = false
            mode = STEADY
        } else {
            request = upSize(size)
            testing = true
            mode = UP
        }
    }

    private fun start64(ns: Long) {
        selected = HINT_SIZE
        if (ns >= FLOOR_SLOW_NS) {
            c64++
            if (c64 >= 2) {
                refSize = HINT_SIZE
                refNs = ns
                probeFrom = 0
                request = FLOOR_SIZE
                testing = true
                mode = PROBE16
            } else {
                request = HINT_SIZE
                testing = true
            }
            return
        }
        c64 = 0
        acceptRung(HINT_SIZE, ns)
    }

    private fun retry64(ns: Long) {
        if (!cliff(HINT_SIZE, ns, FLOOR_SIZE, refNs)) {
            c64 = 0
            acceptRung(HINT_SIZE, ns)
            return
        }
        c64++
        if (c64 < 2) {
            request = HINT_SIZE
            testing = true
            return
        }
        c64 = 0
        selected = FLOOR_SIZE
        rejects++
        anchorSize = 0
        anchorAge = 0L
        baseNs = refNs
        holdBytes = holdFor(rejects)
        holdDone = 0L
        slowCount = 0
        probeFrom = 0
        mode = HOLD
        request = FLOOR_SIZE
        testing = true
    }

    private fun climb(ns: Long) {
        val size = request
        if (!cliff(size, ns, refSize, refNs)) {
            acceptRung(size, ns)
            return
        }
        rejects++
        selected = refSize
        rememberAnchor(refSize)
        baseNs = refNs
        slowCount = 0
        c64 = 0
        probeFrom = 0
        holdBytes = holdFor(rejects)
        holdDone = 0L
        mode = HOLD
        request = refSize
        testing = true
    }

    private fun probe16(ns: Long) {
        val bigNs = refNs
        val origin = probeFrom
        probeFrom = 0
        if (cliff(HINT_SIZE, bigNs, FLOOR_SIZE, ns)) {
            selected = FLOOR_SIZE
            refSize = FLOOR_SIZE
            refNs = ns
            baseNs = ns
            slowCount = 0
            c64 = 0
            // First 16KiB selection is provisional: dwell briefly, take a fresh isolated
            // 16KiB sample, then let retry64 require two proven 64KiB cliff failures before
            // upgrading to the normal FIRST_HOLD / SECOND_HOLD progression.
            rejects = 0
            anchorSize = 0
            anchorAge = 0L
            holdBytes = PROVISIONAL_HOLD
            holdDone = 0L
            mode = HOLD
            request = FLOOR_SIZE
            testing = false
            return
        }
        when (origin) {
            0 -> {
                c64 = 0
                acceptRung(HINT_SIZE, bigNs)
            }
            1 -> {
                slowCount = 0
                c64 = 0
                baseNs = bigNs
                selected = HINT_SIZE
                request = HINT_SIZE
                testing = true
                mode = STEADY
            }
            else -> {
                slowCount = 0
                c64 = 0
                baseNs = bigNs
                selected = HINT_SIZE
                request = HINT_SIZE
                testing = true
                mode = HOLD
            }
        }
    }

    private fun steady(ns: Long) {
        testing = false
        if (selected == HINT_SIZE) c64 = if (ns >= FLOOR_SLOW_NS) c64 + 1 else 0
        if (isSlow(ns)) {
            slowCount++
            if (slowCount >= 2) {
                slowCount = 0
                slowdown(ns, false)
            }
        } else {
            slowCount = 0
            noteClean(ns)
        }
    }

    private fun hold(bytes: Int, ns: Long) {
        testing = false
        if (selected == HINT_SIZE) c64 = if (ns >= FLOOR_SLOW_NS) c64 + 1 else 0
        val slow = isSlow(ns)
        if (slow) {
            slowCount++
            if (slowCount >= 2) {
                slowCount = 0
                slowdown(ns, true)
                return
            }
        } else {
            slowCount = 0
            noteClean(ns)
        }
        holdDone = addBytes(holdDone, bytes.toLong())
        if (holdDone < holdBytes || slow) return
        // Hold drained: take one isolated sample at the current width before probing up,
        // so the upward probe uses a fresh reference, not a noisy overlapped completion.
        refSize = selected
        request = selected
        testing = true
        slowCount = 0
        c64 = 0
        probeFrom = 0
        mode = SAMPLE
    }

    private fun sample(ns: Long) {
        refSize = selected
        if (ns >= SLOW_NS) {
            // A single stall on the first reference can make larger requests look
            // cheap. Reserve one more isolated fresh reference at the same width.
            refNs = ns
            baseNs = ns
            request = selected
            testing = true
            slowCount = 0
            c64 = 0
            probeFrom = 0
            mode = SAMPLE_AGAIN
            return
        }
        refNs = ns
        baseNs = ns
        request = upSize(selected)
        testing = true
        slowCount = 0
        c64 = 0
        probeFrom = 0
        mode = UP
    }

    private fun sampleAgain(ns: Long) {
        val ref = minOf(refNs, ns)
        refSize = selected
        refNs = ref
        baseNs = ref
        request = upSize(selected)
        testing = true
        slowCount = 0
        c64 = 0
        probeFrom = 0
        mode = UP
    }

    private fun slowdown(ns: Long, fromHold: Boolean) {
        val s = selected
        val slow64 = c64
        slowCount = 0
        if (s > HINT_SIZE) {
            if (anchorSize != 0 && s > anchorSize) {
                // baseNs is an absolute latency for width s; express it at anchorSize
                // (s/anchorSize is a power-of-two integer ratio) so the stale wider-width
                // baseline cannot mask a tighter new cap.
                baseNs = maxOf(1L, baseNs / (s / anchorSize))
                // Recurring slowdown soon after promotion: return directly to the earlier
                // reliable anchor, sample it in isolation and hold longer at that width.
                selected = anchorSize
                anchorAge = 0L
                rejects = 0
                refSize = anchorSize
                refNs = 0L
                request = anchorSize
                testing = true
                holdBytes = ANCHOR_HOLD
                holdDone = 0L
                slowCount = 0
                c64 = 0
                probeFrom = 0
                mode = HOLD
                return
            }
            resetLadder()
            return
        }
        if (s == HINT_SIZE) {
            if (slow64 >= 2) {
                if (anchorSize == HINT_SIZE) {
                    anchorSize = 0
                    anchorAge = 0L
                }
                refSize = HINT_SIZE
                refNs = ns
                probeFrom = if (fromHold) 2 else 1
                request = FLOOR_SIZE
                testing = true
                slowCount = 0
                c64 = 0
                mode = PROBE16
            } else {
                slowCount = 0
                c64 = 0
            }
            return
        }
        slowCount = 0
    }
}

internal class ResponsiveReadWindow(private val ceiling: Int = MAX_SIZE) {
    init {
        require(ceiling == MAX_SIZE)
    }

    private var committed = State()
    private var active: Trial? = null
    private var started = false
    private var hintArmed = false
    val selectedBytes: Int get() = committed.selected

    fun suggestSmallRead() {
        if (!started) hintArmed = true
    }

    fun begin(bytes: Int): Trial {
        require(bytes > 0)
        val useHint = !started && hintArmed
        started = true
        hintArmed = false
        val trial = Trial(bytes, useHint)
        active = trial
        return trial
    }

    inner class Trial internal constructor(totalBytes: Int, useHint: Boolean) : ReadPortionTrial {
        private val total = totalBytes.toLong()
        private val state = committed.copy()
        private var consumed = 0L
        private var dead = false
        private var hintPending = false
        private var hintBaseRequest = state.request

        init {
            if (useHint) {
                hintBaseRequest = state.request
                state.request = HINT_SIZE
                state.testing = true
                hintPending = true
            }
        }

        override val requestBytes: Int get() = state.request
        override val testing: Boolean get() = state.testing

        override fun transferred(bytes: Int, ns: Long) {
            if (dead) throw IllegalStateException("transferred after trial ended")
            if (active !== this) throw IllegalStateException("stale transferred")
            if (bytes <= 0 || bytes > MAX_SIZE || bytes.toLong() > total - consumed) {
                dead = true
                if (active === this) active = null
                throw IllegalArgumentException("invalid transfer")
            }
            consumed += bytes.toLong()
            if (bytes != state.request) return
            hintPending = false
            if (ns <= 0L) return
            state.observe(bytes, ns)
        }

        override fun verified() {
            if (dead) throw IllegalStateException("trial ended")
            if (active !== this) throw IllegalStateException("stale verified")
            if (consumed != total) {
                dead = true
                active = null
                throw IllegalStateException("verified before exact total")
            }
            dead = true
            active = null
            if (hintPending) {
                state.request = hintBaseRequest
                hintPending = false
            }
            committed = state.copy()
        }
    }
}
