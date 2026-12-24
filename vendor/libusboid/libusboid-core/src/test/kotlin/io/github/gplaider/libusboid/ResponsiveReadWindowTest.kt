package io.github.gplaider.libusboid

import org.junit.Assert.*
import org.junit.Test

class ResponsiveReadWindowTest {
    private companion object {
        const val K = 1024; const val M = K * K; const val PAGE = 8 * M; const val LIMIT = 2 * M
        const val MIN_HINT = 16 * K; const val FLOOR = 64 * K; const val FEE = 7_000_000L
    }

    private data class Read(val offset: Long, val bytes: Int)
    private class Run { var offset = 0L; var clock = 0L; val reads = mutableListOf<Read>() }

    private fun steady(n: Int): Long = 50_000L + n / 2L
    private fun jitter(offset: Long, clock: Long): Long =
        ((offset * 31L + clock / 997L) % 50_001L) - 25_000L

    private fun assertHint(n: Int, where: String) = assertTrue("$where: hint $n is not a power of two in 16KiB..2MiB",
        n in MIN_HINT..LIMIT && Integer.bitCount(n) == 1)

    private fun assertSelected(window: ResponsiveReadWindow, min: Int, max: Int, where: String) {
        val s = window.selectedBytes
        assertTrue("$where: selectedBytes=$s is not a power of two in $min..$max", s in min..max && Integer.bitCount(s) == 1)
    }

    // One begin(total) per command; only caller-side clipping is applied at command and page ends.
    private fun drive(
        window: ResponsiveReadWindow, total: Int, run: Run,
        commandBytes: Int = PAGE, timing: (Int, Long, Long) -> Long,
    ): List<Int> {
        val requests = ArrayList<Int>(); var left = total
        while (left > 0) {
            val command = minOf(left, commandBytes); val committed = window.selectedBytes
            val trial = window.begin(command); var consumed = 0
            while (consumed < command) {
                val hint = trial.requestBytes; assertHint(hint, "at byte ${run.offset}")
                val n = minOf(hint, command - consumed, PAGE - consumed % PAGE)
                assertTrue("caller clipping must make progress at byte ${run.offset}", n > 0)
                val ns = timing(n, run.offset, run.clock)
                trial.transferred(n, ns); run.reads += Read(run.offset, n); run.offset += n
                run.clock = if (ns <= 0L) run.clock
                    else if (ns > Long.MAX_VALUE - run.clock) Long.MAX_VALUE else run.clock + ns
                consumed += n; requests += n
                assertEquals("selectedBytes changed before verification at byte ${run.offset}", committed, window.selectedBytes)
            }
            assertEquals("selectedBytes changed before verified() at byte ${run.offset}", committed, window.selectedBytes)
            trial.verified(); left -= command
        }
        return requests
    }

    private fun oversizes(run: Run, from: Long, to: Long, cap: Int): Int =
        run.reads.count { it.offset in from until to && it.bytes > cap }

    private inline fun <reified T : Throwable> reject(what: String, block: () -> Unit) {
        val thrown = try { block(); null } catch (t: Throwable) { t }
        assertTrue("$what: expected ${T::class.java.simpleName}, got $thrown", thrown is T)
    }

    @Test fun initialSelectionAndHintsDoNotPublish() {
        val hinted = ResponsiveReadWindow(); val run = Run()
        assertEquals("initial committed size", LIMIT, hinted.selectedBytes)
        hinted.suggestSmallRead(); assertEquals("pre-start hint must not publish", LIMIT, hinted.selectedBytes)
        drive(hinted, PAGE, run) { n, _, _ -> steady(n) } // direct check: only verified() may commit
        val w = ResponsiveReadWindow(); val r = Run(); drive(w, PAGE, r) { n, _, _ -> steady(n) }
        assertEquals("healthy reads should finish wide", LIMIT, w.selectedBytes)
        w.suggestSmallRead(); assertEquals("later hint must not publish immediately", LIMIT, w.selectedBytes)
        drive(w, PAGE, r) { n, _, _ -> steady(n) }
        assertEquals("later hint must not disrupt healthy wide reads", LIMIT, w.selectedBytes)
    }

    @Test fun rejectsInvalidArgumentsAndLifecycleViolations() {
        val w = ResponsiveReadWindow(); reject<IllegalArgumentException>("begin(0)") { w.begin(0) }
        reject<IllegalArgumentException>("begin(-1)") { w.begin(-1) }
        val zero = w.begin(100)
        reject<IllegalArgumentException>("transfer(0)") { zero.transferred(0, 1L) }
        assertEquals("transfer(0) must not publish", LIMIT, w.selectedBytes)
        reject<IllegalStateException>("valid transfer after transfer(0)") { zero.transferred(100, 1L) }
        reject<IllegalStateException>("verified after transfer(0)") { zero.verified() }
        assertEquals("invalid transfer(0) must not publish", LIMIT, w.selectedBytes)
        val negative = w.begin(100)
        reject<IllegalArgumentException>("transfer(-1)") { negative.transferred(-1, 1L) }
        assertEquals("transfer(-1) must not publish", LIMIT, w.selectedBytes)
        reject<IllegalStateException>("valid transfer after transfer(-1)") { negative.transferred(100, 1L) }
        reject<IllegalStateException>("verified after transfer(-1)") { negative.verified() }
        assertEquals("invalid transfer(-1) must not publish", LIMIT, w.selectedBytes)
        val t = w.begin(100)
        t.transferred(100, 1L); t.verified()
        reject<IllegalStateException>("post-commit transfer") { t.transferred(1, 1L) }
        reject<IllegalStateException>("double verified") { t.verified() }
        val early = w.begin(PAGE); early.transferred(1, 1L)
        reject<IllegalStateException>("early verified") { early.verified() }
        assertEquals("early verification must not publish", LIMIT, w.selectedBytes)
        val newer = w.begin(1); reject<IllegalStateException>("stale verified") { early.verified() }
        newer.transferred(1, 1L); newer.verified(); assertSelected(w, MIN_HINT, LIMIT, "after rejected calls")
    }

    @Test fun oldQueuedLengthsAreLegalButOverfeedPastRemainingIsRejected() {
        val w = ResponsiveReadWindow(); val t = w.begin(PAGE); val old = t.requestBytes; var used = 0
        t.transferred(old, 8_000_000L); used += old; t.transferred(old, 8_000_000L); used += old // old length legal while bytes remain
        assertEquals("unverified work must not publish", LIMIT, w.selectedBytes)
        while (PAGE - used > 1) { val n = minOf(old, PAGE - used - 1); t.transferred(n, steady(n)); used += n }
        reject<IllegalArgumentException>("overfeed past remaining total") { t.transferred(2, 1L) }
        assertEquals("unverified work must not publish", LIMIT, w.selectedBytes)
        reject<IllegalStateException>("valid transfer after overfeed") { t.transferred(1, steady(1)) }
        reject<IllegalStateException>("verified after overfeed") { t.verified() }
        assertEquals("overfeed must not publish", LIMIT, w.selectedBytes)
        val fresh = w.begin(PAGE)
        var freshUsed = 0
        fresh.transferred(old, 8_000_000L); freshUsed += old
        fresh.transferred(old, 8_000_000L); freshUsed += old // old length legal while bytes remain
        assertEquals("unverified work must not publish", LIMIT, w.selectedBytes)
        while (PAGE - freshUsed > 1) { val n = minOf(old, PAGE - freshUsed - 1); fresh.transferred(n, steady(n)); freshUsed += n }
        fresh.transferred(1, steady(1)); fresh.verified()
        assertSelected(w, MIN_HINT, LIMIT, "after exact accounting")
    }

    @Test fun overflowBeyondQualifiedCeilingInvalidatesTrialEvenWithinRemainingTotal() {
        val w = ResponsiveReadWindow(); val t = w.begin(PAGE)
        assertTrue("overflow must fit within remaining total", LIMIT + 1 <= PAGE)
        reject<IllegalArgumentException>("transfer beyond 2MiB qualified ceiling") { t.transferred(LIMIT + 1, 1L) }
        assertEquals("overflow must not publish", LIMIT, w.selectedBytes)
        reject<IllegalStateException>("valid transfer after ceiling overflow") { t.transferred(1, 1L) }
        reject<IllegalStateException>("verified after ceiling overflow") { t.verified() }
        assertEquals("overflow must not publish", LIMIT, w.selectedBytes)
        val fresh = w.begin(1); fresh.transferred(1, 1L); fresh.verified()
        assertSelected(w, MIN_HINT, LIMIT, "after ceiling overflow")
    }

    @Test fun abandonedPartialAndFullTrialsCannotPublish() {
        val w = ResponsiveReadWindow(); val partial = w.begin(PAGE); partial.transferred(LIMIT, 8_000_000L)
        reject<IllegalStateException>("incomplete partial") { partial.verified() }
        assertEquals("partial trial must not publish", LIMIT, w.selectedBytes)
        val full = w.begin(PAGE); var used = 0
        while (used < PAGE) {
            val n = minOf(full.requestBytes, PAGE - used); full.transferred(n, 8_000_000L); used += n
            assertEquals("fully fed unverified trial must not publish", LIMIT, w.selectedBytes)
        }
        val newer = w.begin(1); reject<IllegalStateException>("abandoned full trial") { full.verified() }
        reject<IllegalStateException>("superseded partial trial") { partial.verified() }
        assertEquals("abandoned trials must not publish", LIMIT, w.selectedBytes)
        newer.transferred(1, steady(1)); newer.verified(); assertSelected(w, MIN_HINT, LIMIT, "after abandon")
    }

    @Test fun nonpositiveAndExtremeDurationsDoNotCorruptAccounting() {
        for (bad in listOf(0L, -1L, Long.MIN_VALUE, Long.MAX_VALUE)) {
            val w = ResponsiveReadWindow(); val run = Run(); var badLeft = 4
            drive(w, PAGE + 1, run, commandBytes = PAGE + 1) { n, _, _ -> if (badLeft > 0) { badLeft--; bad } else steady(n) }
            assertSelected(w, MIN_HINT, LIMIT, "after duration $bad")
            drive(w, PAGE, run) { n, _, _ -> steady(n) }
            assertEquals("accounting after $bad (including one-byte tail)", 2L * PAGE + 1, run.offset)
            assertSelected(w, MIN_HINT, LIMIT, "after healthy command following $bad")
        }
    }

    @Test fun steadyProportionalLatencyIsWideAtLeast90PercentAfterFirst8MiB() {
        val w = ResponsiveReadWindow(); val run = Run()
        drive(w, 96 * M, run) { n, _, _ -> steady(n) }
        assertEquals("steady load must finish wide", LIMIT, w.selectedBytes)
        val post = run.reads.filter { it.offset >= PAGE }
        val total = post.sumOf { it.bytes.toLong() }; val wide = post.filter { it.bytes == LIMIT }.sumOf { it.bytes.toLong() }
        assertTrue("steady: only ${wide * 100 / total}% of post-warmup bytes were 2MiB", wide * 10 >= total * 9)
    }

    @Test fun fixedAndHighFixedCostLatenciesStayWideAfter64MiB() {
        val cases = listOf<Pair<String, (Int) -> Long>>(
            "fixed 500us" to { _ -> 500_000L },
            "100us + 35ns/byte" to { n -> 100_000L + 35L * n },
        )
        for ((label, cost) in cases) {
            val w = ResponsiveReadWindow(); val run = Run()
            drive(w, 64 * M, run) { n, _, _ -> cost(n) }
            assertEquals("$label: selection after 64MiB", LIMIT, w.selectedBytes)
            val from = run.reads.size
            drive(w, 24 * M, run) { n, _, _ -> cost(n) }
            assertEquals("$label: selection must stay wide after 64MiB", LIMIT, w.selectedBytes)
            val tail = run.reads.drop(from); val total = tail.sumOf { it.bytes.toLong() }
            val wide = tail.filter { it.bytes == LIMIT }.sumOf { it.bytes.toLong() }
            assertTrue("$label: only ${wide * 100 / total}% of post-64MiB bytes were 2MiB", wide * 10 >= total * 9)
        }
    }

    @Test fun oneIsolated8msOutlierRecoversToWide() {
        val w = ResponsiveReadWindow(); val run = Run()
        drive(w, 24 * M, run) { n, _, _ -> steady(n) }
        assertEquals("warmup should be wide", LIMIT, w.selectedBytes)
        var outliers = 0
        val timing = { n: Int, offset: Long, _: Long ->
            if (offset == 24L * M) { outliers++; 8_000_000L } else steady(n)
        }
        drive(w, PAGE, run, timing = timing); var commands = 1
        while (w.selectedBytes != LIMIT && commands < 8) { drive(w, PAGE, run, timing = timing); commands++ }
        assertEquals("outlier count", 1, outliers)
        assertEquals("did not recover within $commands commands", LIMIT, w.selectedBytes)
    }

    @Test fun penalizedRequestsSettleAtEachCapWithBoundedOversizes() {
        for (jittered in listOf(false, true)) for (cap in listOf(64 * K, 128 * K, 256 * K, 512 * K, 1024 * K)) {
            val w = ResponsiveReadWindow(); val run = Run()
            drive(w, 240 * M, run, commandBytes = 3 * PAGE) { n, offset, clock ->
                steady(n) + (if (jittered) jitter(offset, clock) else 0L) + (if (n > cap) FEE else 0L)
            }
            val tag = "${if (jittered) "jittered" else "steady"}, cap=${cap / K}KiB"
            val first48 = oversizes(run, 0L, 48L * M, cap); val allOversizes = oversizes(run, 0L, 240L * M, cap)
            assertTrue("$tag: $first48 oversizes in first 48MiB (limit 8)", first48 <= 8)
            assertTrue("$tag: $allOversizes oversizes in 240MiB (limit 12)", allOversizes <= 12)
            assertSelected(w, FLOOR, cap, tag)
            val floor = minOf(cap, 128 * K); val total = run.reads.sumOf { it.bytes.toLong() }
            val large = run.reads.filter { it.bytes >= floor }.sumOf { it.bytes.toLong() }
            assertTrue("$tag: only ${large * 100 / total}% of bytes used >=${floor / K}KiB", large * 2 > total)
        }
    }

    @Test fun isolatedSlow64KiBSampleAfterWiderKeepsHealthy64KiBSelection() {
        val w = ResponsiveReadWindow(); val run = Run()
        drive(w, 24 * M, run) { n, _, _ -> steady(n) }
        assertEquals("warmup should be wide", LIMIT, w.selectedBytes)
        val start = 24L * M; var sawWider = true; var injected = 0
        val timing = { n: Int, offset: Long, _: Long ->
            when {
                offset < start -> steady(n)
                n > FLOOR -> { sawWider = true; steady(n) + FEE }
                sawWider && injected == 0 && n == FLOOR -> { injected++; 350_000L }
                else -> steady(n)
            }
        }
        drive(w, 80 * M, run, timing = timing)
        assertEquals("isolated 64KiB sample not observed after wider request", 1, injected)
        val over = oversizes(run, start, start + 80L * M, FLOOR)
        assertTrue("$over oversizes in 64KiB phase (limit 14)", over <= 14)
        assertEquals("64KiB tier should remain selected", FLOOR, w.selectedBytes)
        val phase = run.reads.filter { it.offset >= start }; val total = phase.sumOf { it.bytes.toLong() }
        val atLeast64 = phase.filter { it.bytes >= FLOOR }.sumOf { it.bytes.toLong() }
        assertTrue("only ${atLeast64 * 100 / total}% of phase bytes were >=64KiB", atLeast64 * 2 > total)
    }

    @Test fun healthyTo128KiBTo64KiBToHealthyPhasesRecover() {
        val w = ResponsiveReadWindow(); val run = Run()
        val cost = { n: Int, offset: Long ->
            val cap = when { offset < 48L * M -> 0; offset < 128L * M -> 128 * K; offset < 208L * M -> FLOOR; else -> 0 }
            steady(n) + if (cap > 0 && n > cap) FEE else 0L
        }
        drive(w, 48 * M, run) { n, o, _ -> cost(n, o) }
        assertEquals("healthy phase should stay wide", LIMIT, w.selectedBytes)
        drive(w, 80 * M, run) { n, o, _ -> cost(n, o) }
        assertEquals("128KiB slow phase should settle at 128KiB", 128 * K, w.selectedBytes)
        drive(w, 80 * M, run) { n, o, _ -> cost(n, o) }
        assertEquals("64KiB slow phase should settle at 64KiB", FLOOR, w.selectedBytes)
        drive(w, 192 * M, run) { n, o, _ -> cost(n, o) }
        assertEquals("final healthy phase should recover to 2MiB", LIMIT, w.selectedBytes)
        val over128 = oversizes(run, 48L * M, 128L * M, 128 * K); val over64 = oversizes(run, 128L * M, 208L * M, FLOOR)
        assertTrue("$over128 oversizes in 128KiB phase (limit 14)", over128 <= 14)
        assertTrue("$over64 oversizes in 64KiB phase (limit 14)", over64 <= 14)
    }

    @Test fun anchorIsReturnedDirectlyAfterRepromotionAndStillRecovers() {
        for (cap in listOf(FLOOR, 128 * K)) {
            val w = ResponsiveReadWindow(); val run = Run()
            val capped = { n: Int, _: Long, _: Long -> steady(n) + if (n > cap) FEE else 0L }
            drive(w, 80 * M, run, timing = capped)
            assertEquals("cap=$cap setup", cap, w.selectedBytes)
            drive(w, 140 * M, run) { n, _, _ -> steady(n) }
            assertEquals("cap=$cap re-promotion", LIMIT, w.selectedBytes)
            val start = run.offset
            drive(w, PAGE, run, timing = capped)
            assertEquals("cap=$cap direct anchor return", cap, w.selectedBytes)
            val over = oversizes(run, start, start + PAGE, cap)
            assertTrue("cap=$cap: $over oversizes during anchor return (limit 2)", over <= 2)
            val phase = run.reads.filter { it.offset >= start }
            assertTrue("cap=$cap: anchor return must not re-climb below anchor", phase.all { it.bytes >= cap })
            drive(w, 150 * M, run) { n, _, _ -> steady(n) }
            assertEquals("cap=$cap recovery after anchor hold", LIMIT, w.selectedBytes)
        }
    }

    @Test fun wideHealthyBytesExpireAnchorAndAllowNewCap() {
        val w = ResponsiveReadWindow(); val run = Run()
        val cap128 = { n: Int, _: Long, _: Long -> steady(n) + if (n > 128 * K) FEE else 0L }
        drive(w, 80 * M, run, timing = cap128)
        assertEquals("anchor setup", 128 * K, w.selectedBytes)
        drive(w, 140 * M, run) { n, _, _ -> steady(n) }
        assertEquals("re-promoted before anchor check", LIMIT, w.selectedBytes)
        drive(w, PAGE, run, timing = cap128)
        assertEquals("anchor alive before expiry", 128 * K, w.selectedBytes)
        drive(w, 150 * M, run) { n, _, _ -> steady(n) }
        assertEquals("recovered wide before expiry", LIMIT, w.selectedBytes)
        drive(w, 96 * M, run) { n, _, _ -> steady(n) }
        assertEquals("healthy wide transfer stays wide", LIMIT, w.selectedBytes)
        val cap256 = { n: Int, _: Long, _: Long -> steady(n) + if (n > 256 * K) FEE else 0L }
        val start = run.offset
        drive(w, PAGE, run, timing = cap256)
        assertEquals("expired anchor must not be reused", 256 * K, w.selectedBytes)
        drive(w, 64 * M, run, timing = cap256)
        assertEquals("new 256KiB cap persists", 256 * K, w.selectedBytes)
        val over = oversizes(run, start, start + 64L * M, 256 * K)
        assertTrue("$over oversizes while learning 256KiB (limit 8)", over <= 8)
    }

    @Test fun abandonedTrialsCannotAlterNextCommittedPolicy() {
        val control = ResponsiveReadWindow(); val subject = ResponsiveReadWindow()
        val setup = { w: ResponsiveReadWindow, r: Run ->
            drive(w, 80 * M, r) { n, _, _ -> steady(n) + if (n > 128 * K) FEE else 0L }
            drive(w, 140 * M, r) { n, _, _ -> steady(n) }
            assertEquals("setup should be re-promoted", LIMIT, w.selectedBytes)
        }
        val controlRun = Run(); setup(control, controlRun)
        val subjectRun = Run(); setup(subject, subjectRun)
        val abandonedWide = subject.begin(96 * M)
        repeat(48) { abandonedWide.transferred(LIMIT, steady(LIMIT)) }
        val abandonedSlow = subject.begin(PAGE)
        abandonedSlow.transferred(abandonedSlow.requestBytes, steady(LIMIT) + FEE)
        abandonedSlow.transferred(abandonedSlow.requestBytes, steady(LIMIT) + FEE)
        assertEquals("abandoned trials must not publish", LIMIT, subject.selectedBytes)
        val cap256 = { n: Int, _: Long, _: Long -> steady(n) + if (n > 256 * K) FEE else 0L }
        drive(control, PAGE, controlRun, timing = cap256)
        drive(subject, PAGE, subjectRun, timing = cap256)
        assertEquals("abandoned history changed committed policy", control.selectedBytes, subject.selectedBytes)
        assertEquals("anchor must still govern next slowdown", 128 * K, subject.selectedBytes)
    }

    @Test fun singleSlowSampleReferenceAfterHoldDoesNotHideStable256KiBCap() {
        val w = ResponsiveReadWindow(); val run = Run()
        val cap = 256 * K; val fee = 11_000_000L
        var injected = 0; var settledAtCap = false; var armSample = false

        fun phase(total: Long, capped: Boolean) {
            var left = total
            while (left > 0) {
                val command = minOf(left, PAGE.toLong()).toInt()
                val committed = w.selectedBytes
                val trial = w.begin(command); var consumed = 0
                while (consumed < command) {
                    val hint = trial.requestBytes; assertHint(hint, "at byte ${run.offset}")
                    val n = minOf(hint, command - consumed, PAGE - consumed % PAGE)
                    assertTrue("caller clipping must make progress at byte ${run.offset}", n > 0)
                    val testingBefore = trial.testing
                    val ns: Long = if (capped && armSample) {
                        armSample = false
                        assertEquals("slow reference must be the fresh 256KiB sample", cap, n)
                        injected++
                        9_000_000L
                    } else {
                        steady(n) + if (capped && n > cap) fee else 0L
                    }
                    trial.transferred(n, ns); run.reads += Read(run.offset, n); run.offset += n
                    run.clock = if (ns <= 0L) run.clock
                        else if (ns > Long.MAX_VALUE - run.clock) Long.MAX_VALUE else run.clock + ns
                    consumed += n
                    assertEquals("selectedBytes changed before verification at byte ${run.offset}", committed, w.selectedBytes)
                    if (capped && injected == 0 && w.selectedBytes == cap) {
                        if (!trial.testing && trial.requestBytes == cap) settledAtCap = true
                        else if (settledAtCap && !testingBefore && trial.testing && trial.requestBytes == cap) {
                            armSample = true
                        }
                    }
                }
                assertEquals("selectedBytes changed before verified() at byte ${run.offset}", committed, w.selectedBytes)
                trial.verified(); left -= command.toLong()
            }
        }

        phase(240L * M, true)
        val cappedEnd = run.offset
        assertTrue("expected a slow fresh SAMPLE reference to be injected, got $injected", injected >= 1)
        val excess = oversizes(run, 120L * M, cappedEnd, cap)
        assertTrue("$excess oversized requests after 120MiB (limit 2)", excess <= 2)
        assertEquals("256KiB cap should remain selected", cap, w.selectedBytes)
        phase(200L * M, false)
        assertEquals("healthy recovery should return to wide reads", LIMIT, w.selectedBytes)
    }

    @Test fun tighterCapAfterAnchorReturnIsNotMaskedByStaleWideBaseline() {
        val w = ResponsiveReadWindow(); val run = Run()
        val fee = 15_000_000L
        val link = { n: Int -> 50_000L + 7L * n }
        val cap128 = { n: Int, _: Long, _: Long -> link(n) + if (n > 128 * K) fee else 0L }
        val cap64 = { n: Int, _: Long, _: Long -> link(n) + if (n > FLOOR) fee else 0L }
        val healthy = { n: Int, _: Long, _: Long -> link(n) }
        drive(w, 24 * M, run, timing = cap128)
        assertEquals("128KiB phase should remember a 128KiB cap", 128 * K, w.selectedBytes)
        drive(w, 48 * M, run, timing = healthy)
        assertEquals("healthy phase should promote at least to 2MiB", LIMIT, w.selectedBytes)
        val tightStart = run.offset
        drive(w, 24 * M, run, timing = cap64)
        val tightEnd = run.offset
        assertEquals("tighter phase should re-learn 64KiB", FLOOR, w.selectedBytes)
        val tight = run.reads.filter { it.offset in tightStart until tightEnd }
        assertTrue("tighter phase must open with two consecutive wide slow reads",
            tight.size >= 2 && tight[0].bytes == LIMIT && tight[1].bytes == LIMIT &&
                tight[1].offset == tight[0].offset + LIMIT)
        val over = oversizes(run, tightStart, tightEnd, FLOOR)
        assertTrue("$over oversized reads in tighter 64KiB phase (limit 10)", over <= 10)
        drive(w, 260 * M, run, timing = healthy)
        assertEquals("healthy tail should recover to 2MiB", LIMIT, w.selectedBytes)
    }

    private fun tinyBurst(run: Run): Int {
        val start = run.reads.indexOfFirst { it.bytes == MIN_HINT }
        if (start < 0) return 0
        return run.reads.drop(start).takeWhile { it.bytes <= MIN_HINT }.size
    }

    @Test fun transientSlow64KiBPairThenHealthyRecoversFreshAndAfterSteadyWide() {
        for (afterWide in listOf(false, true)) {
            val tag = if (afterWide) "after steady wide traffic" else "fresh window"
            val w = ResponsiveReadWindow(); val run = Run()
            if (afterWide) {
                drive(w, 24 * M, run) { n, _, _ -> steady(n) }
                assertEquals("$tag: warmup should be wide", LIMIT, w.selectedBytes)
                repeat(2) { drive(w, LIMIT, run, commandBytes = LIMIT) { _, _, _ -> 8_000_000L } }
                assertEquals("$tag: two slow wide reads should reset to 64KiB", FLOOR, w.selectedBytes)
            }
            var slow64 = 2
            drive(w, 24 * M, run) { n, _, _ ->
                if (slow64 > 0 && n == FLOOR) { slow64--; 8_000_000L } else steady(n)
            }
            assertEquals("$tag: both initial slow 64KiB reads were not observed", 0, slow64)
            val burst = tinyBurst(run)
            assertTrue("$tag: provisional tiny burst $burst (limit 70)", burst in 1..70)
            assertEquals("$tag: healthy input should recover to 2MiB", LIMIT, w.selectedBytes)
        }
    }

    @Test fun provisionalDwellAcrossCommandVerificationBoundariesRecoversInBoundedBurst() {
        val w = ResponsiveReadWindow(); val run = Run()
        drive(w, 2 * FLOOR, run, commandBytes = 2 * FLOOR) { n, _, _ ->
            if (n == FLOOR) 8_000_000L else steady(n)
        }
        assertEquals("two slow 64KiB reads should publish 64KiB until the 16KiB probe samples",
            FLOOR, w.selectedBytes)
        drive(w, 256 * K, run, commandBytes = 256 * K) { n, _, _ -> steady(n) }
        assertEquals("provisional 16KiB dwell must publish only at verified()", MIN_HINT, w.selectedBytes)
        repeat(3) { drive(w, 256 * K, run, commandBytes = 256 * K) { n, _, _ -> steady(n) } }
        assertEquals("provisional dwell must persist across command boundaries", MIN_HINT, w.selectedBytes)
        drive(w, 24 * M, run) { n, _, _ -> steady(n) }
        val burst = tinyBurst(run)
        assertTrue("cross-command provisional tiny burst $burst (limit 70)", burst in 1..70)
        assertEquals("cross-command healthy tail should recover to 2MiB", LIMIT, w.selectedBytes)
    }

    @Test fun sustained16KiBCapKeepsLongHoldsWithoutOscillationOrOversizeRunaway() {
        val w = ResponsiveReadWindow(); val run = Run()
        val cap = MIN_HINT
        val timing = { n: Int, _: Long, _: Long -> steady(n) + if (n > cap) FEE else 0L }
        var left = 240L * M
        while (left > 0) {
            val command = minOf(left, PAGE.toLong()).toInt()
            drive(w, command, run, commandBytes = command, timing = timing)
            left -= command
            assertEquals("true 16KiB cap must not oscillate at verified() boundary at byte ${run.offset}",
                cap, w.selectedBytes)
        }
        val over = run.reads.filter { it.bytes > cap }
        assertTrue("sustained 16KiB cap: ${over.size} oversize reads in 240MiB (limit 10)", over.size <= 10)
        val burstStarts = ArrayList<Long>()
        for (read in over) {
            if (burstStarts.isEmpty() || read.offset - burstStarts.last() > 4L * M) burstStarts += read.offset
        }
        val gaps = (1 until burstStarts.size).map { burstStarts[it] - burstStarts[it - 1] }
        assertTrue("sustained 16KiB cap: expected FIRST_HOLD-scale gap in 45..100MiB, got $gaps",
            gaps.any { it >= 45L * M && it < 100L * M })
        assertTrue("sustained 16KiB cap: expected SECOND_HOLD-scale gap >=150MiB, got $gaps",
            gaps.any { it >= 150L * M })
    }

    @Test fun singleSlowWideTrialAfterShortRecoveryCannotKeepControllerAt16KiB() {
        val w = ResponsiveReadWindow(); val run = Run()
        var slow64 = 2
        var slowFirstWide = true
        drive(w, 24 * M, run) { n, _, _ ->
            when {
                slow64 > 0 && n == FLOOR -> { slow64--; 8_000_000L }
                slowFirstWide && n > MIN_HINT -> { slowFirstWide = false; 8_000_000L }
                else -> steady(n)
            }
        }
        assertEquals("initial slow 64KiB reads were not observed", 0, slow64)
        assertFalse("first wide trial just after the short recovery was not observed", slowFirstWide)
        val burst = tinyBurst(run)
        assertTrue("one slow wide trial must not extend the tiny burst: $burst (limit 70)", burst in 1..70)
        assertEquals("one slow wide trial alone must not keep controller at 16KiB", LIMIT, w.selectedBytes)
    }
}
