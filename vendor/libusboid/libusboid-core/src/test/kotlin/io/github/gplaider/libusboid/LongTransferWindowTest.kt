package io.github.gplaider.libusboid

import java.io.IOException
import java.nio.ByteBuffer
import java.util.ArrayDeque
import org.junit.Assert.*
import org.junit.Test

class LongTransferWindowTest {
    private val m = 1048576
    private val group = 8 * m

    private fun normal(size: Int): Long = 60000L + size.toLong() * 7 / 10

    private fun LongTransferWindow.Trial.feed(
        length: Int = group, delay: (Int, Int) -> Long = { _, size -> normal(size) },
    ): List<Pair<Int, Int>> {
        val portions = mutableListOf<Pair<Int, Int>>()
        var at = 0
        while (at < length) {
            val n = minOf(length - at, requestBytes)
            assertTrue(n in 512..m && n % 512 == 0)
            portions.add(at to n)
            transferred(n, delay(at,n))
            at += n
        }
        assertEquals(length, at)
        return portions
    }

    private fun steady(cap: Int = m): LongTransferWindow {
        val window = LongTransferWindow(cap, output = true)
        val initial = window.begin(group)
        val sizes = initial.feed()
        assertEquals(16384, sizes[0].second)
        assertEquals(cap, sizes[1].second)
        assertEquals(16384, window.selectedBytes)
        initial.verified()
        assertEquals(cap, window.selectedBytes)
        return window
    }

    @Test fun anIncompleteCommandCannotCommitAndACompleteOneCannotCommitTwice() {
        val window = LongTransferWindow(m, output = true)
        val trial = window.begin(group)
        trial.transferred(16384, 100000)
        assertThrows(IllegalStateException::class.java) { trial.verified() }
        assertEquals(16384, window.selectedBytes)
        val next = window.begin(group)
        next.feed()
        next.verified()
        assertThrows(IllegalStateException::class.java) { next.verified() }
        assertEquals(m, window.selectedBytes)
    }

    @Test fun shortTailsAreAlignedAndNeverChangeTheSessionLimit() {
        for (cap in listOf(m, m/4)) {
            val window = steady(cap)
            for (tail in listOf(512, 4096, cap-512, cap+512, 2*m-512)) {
                val trial = window.begin(tail)
                assertTrue(trial.feed(tail) { _, _ -> 70000000L }.all { it.second <= cap })
                trial.verified()
                assertEquals(cap, window.selectedBytes)
            }
        }
    }

    @Test fun twoSlowPortionsCanChangeOnlyTheUnsentSuffix() {
        for (cap in listOf(m, m/4)) {
            val window = steady(cap)
            val trial = window.begin(group)
            val pieces = trial.feed { start, n ->
                normal(n) + if (start >= 2*m && n == cap) 5000000L else 0L
            }
            assertEquals(2, pieces.count { it.first >= 2*m && it.second == cap })
            assertEquals(2*m+2*cap, pieces.first { it.second != cap }.first)
            assertEquals(cap, window.selectedBytes)
            trial.verified()
            assertEquals(cap/4, window.selectedBytes)
        }
    }

    @Test fun aLatencyPlateauCanSpanSeveralTiers() {
        for (cap in listOf(m, m/4)) for (limit in listOf(65536, 16384)) {
            val window = steady(cap)
            val trial = window.begin(group)
            val pieces = trial.feed { start, n ->
                normal(n) + if (start >= 2*m && n > limit) 12000000L else 0L
            }
            assertTrue(pieces.takeLast(4).all { it.second == limit })
            assertEquals(cap, window.selectedBytes)
            trial.verified()
            assertEquals(limit, window.selectedBytes)
        }
    }

    @Test fun isolatedPausesAndProportionalChangesDoNotCauseAStickyDrop() {
        for (kind in listOf("one", "two", "byte-rate")) {
            val window = steady()
            val trial = window.begin(group)
            val sizes = trial.feed { start, n ->
                when {
                    kind == "byte-rate" && start >= 2*m -> n * 8L + 160000L
                    start == 2*m || (kind == "two" && start == 5*m) -> normal(n) + 25000000
                    else -> normal(n)
                }
            }
            if (kind != "byte-rate") assertTrue(sizes.all { it.second == m })
            trial.verified()
            assertEquals(m, window.selectedBytes)
        }
    }

    @Test fun recoveryUsesNewInputAndCanRestoreTheCeiling() {
        val window = steady()
        val start = window.begin(group)
        start.feed { _, n -> normal(n) + if (n == m) 6000000L else 0L }
        start.verified()
        assertEquals(m/4, window.selectedBytes)
        var probes = 0
        repeat(10) {
            val trial = window.begin(group)
            val old = window.selectedBytes
            val sizes = trial.feed()
            if (old == m/4 && sizes.first().second == m) probes++
            assertEquals(old, window.selectedBytes)
            trial.verified()
        }
        assertEquals(1, probes)
        assertEquals(m, window.selectedBytes)
    }

    @Test fun blockedTransfersUseConservativePortionsOnlyAfterTheStall() {
        val window = steady()
        val trial = window.begin(group)
        val sizes = trial.feed { start,n -> if (start == m) 450000000L else normal(n) }
        assertEquals(listOf(m,m), sizes.take(2).map { it.second })
        assertTrue(sizes.drop(2).all { it.second == 16384 })
        assertEquals(m, window.selectedBytes)
        trial.verified()
        assertEquals(16384, window.selectedBytes)
    }

    @Test fun repeatedIsolatedStallsAreJudgedAgainstTheWholeGap() {
        for (direction in listOf(false, true)) {
            for (cost in listOf(100000L, 1600000L)) {
                val window = if (direction) steady() else LongTransferWindow(m, false)
                val first = window.begin(group)
                val opening = first.feed { at, n ->
                    normal(n) + if (at == m || at == 5 * m) 12000000L else 0L
                }
                assertTrue(opening.all { it.second == m })
                first.verified()
                val trial = window.begin(group)
                val order = trial.feed { at, n ->
                    when {
                        n == m / 4 -> cost
                        at == m -> 12000000L
                        else -> normal(n)
                    }
                }
                assertEquals(List(2) { m }, order.take(2).map { it.second })
                assertEquals(m / 4, order[2].second)
                assertEquals(m, window.selectedBytes)
                trial.verified()
                // One slow quarter would still look cheap against the full
                // stall. It loses after counting the three cheap requests.
                assertEquals(if (cost < 1000000L) m / 4 else m, window.selectedBytes)
            }
        }
    }

    @Test fun oldOrUnverifiedPausesCannotTriggerAnEarlyReduction() {
        val window = steady()
        fun onePause(commit: Boolean) {
            val trial = window.begin(group)
            val sizes = trial.feed { at, n -> normal(n) + if (at == m) 12000000L else 0L }
            assertTrue(sizes.all { it.second == m })
            if (commit) trial.verified()
        }
        onePause(false)
        onePause(true)
        window.begin(group).apply { feed(); verified() }
        onePause(true)
    }

    @Test fun aLongSuccessfulStallNeedsEightConsecutiveSmallCompletionsBeforeRecovery() {
        for (cap in listOf(m, m / 4)) {
            for (consecutive in listOf(0, 7, 8, 12)) {
                val window = steady(cap)
                val trial = window.begin(group)
                val sizes = trial.feed { at, n ->
                    when (at) {
                        0 -> 600000000L
                        group - (consecutive + 1) * 16384 -> 3000000L
                        else -> normal(n)
                    }
                }
                assertTrue(sizes.drop(1).all { it.second == 16384 })
                assertEquals(cap, window.begin(group).requestBytes)
                trial.verified()
                assertEquals(16384, window.selectedBytes)
                val follow = window.begin(group)
                assertEquals(if (consecutive >= 8) 65536 else 16384, follow.requestBytes)
                follow.feed()
                assertEquals(16384, window.selectedBytes)
                follow.verified()
                assertEquals(if (consecutive >= 8) 65536 else 16384, window.selectedBytes)
            }
        }
    }

    @Test fun aSinglePauseOnTheFirstFullWriteDoesNotSuppressTheFollowingFileBatches() {
        for (cap in listOf(m/4, m)) {
            val window = LongTransferWindow(cap, output = true)
            repeat(8) { batch ->
                val trial = window.begin(group)
                val pieces = trial.feed { at, n ->
                    normal(n) + if (batch == 0 && at == 16384) 12000000L else 0L
                }
                if (batch == 0) {
                    assertEquals(listOf(16384, cap, cap / 4, cap), pieces.take(4).map { it.second })
                    assertTrue(pieces.drop(3).dropLast(1).all { it.second == cap })
                    assertEquals(cap - 16384 - cap / 4, pieces.last().second)
                } else {
                    assertEquals(List(group / cap) { cap }, pieces.map { it.second })
                }
                trial.verified()
                assertEquals(cap, window.selectedBytes)
            }
        }
    }

    @Test fun twoSlowLargeWritesAtStartupStillReduceTheLimitOnFreshBytes() {
        for (cap in listOf(m/4, m)) {
            val window = LongTransferWindow(cap, output = true)
            val trial = window.begin(group)
            val pieces = trial.feed { _, n -> normal(n) + if (n > cap/4) 4000000L else 0L }
            assertEquals(listOf(16384,cap,cap/4,cap,cap/4), pieces.take(5).map { it.second })
            assertTrue(pieces.drop(4).all { it.second <= cap/4 })
            assertEquals(16384, window.selectedBytes)
            trial.verified()
            assertEquals(cap/4, window.selectedBytes)
        }
    }

    @Test fun onlyAVerifiedSlowEndingCanProbeTheNextCommand() {
        for (cap in listOf(m/4,m)) for (startAtCap in listOf(false,true)) {
            val window = if (startAtCap) steady(cap) else LongTransferWindow(cap, output = true)
            val first = window.begin(group)
            first.feed { at, n -> normal(n) + if (at >= group - 2 * cap) 4000000L else 0L }
            assertEquals(if (startAtCap) cap else 16384, window.begin(group).requestBytes)
            first.verified()
            assertEquals(cap, window.selectedBytes)
            assertEquals(cap, window.begin(512).requestBytes)
            val next = window.begin(group)
            val parts = next.feed { _, n -> normal(n) + if (n > cap/4) 4000000L else 0L }
            assertTrue(parts.all { it.second <= cap / 4 })
            assertEquals(cap, window.selectedBytes)
            next.verified()
            assertEquals(cap / 4, window.selectedBytes)
        }
    }

    @Test fun oneDelayAtTheEndDoesNotChangeTheNextCommand() {
        val window = steady()
        val first = window.begin(group)
        first.feed { at, n -> normal(n) + if (at == group - m) 12000000L else 0L }
        first.verified()
        assertEquals(m, window.begin(group).requestBytes)
    }

    @Test fun aSingleStartupPauseNeedsTwoFreshSmallSamplesBeforeSizingUp() {
        val window = LongTransferWindow(m, output = true)
        val trial = window.begin(group)
        val sizes = trial.feed { start,n -> if (start == 0) 25000000L else normal(n) }
        assertEquals(listOf(16384,16384,16384,m),sizes.take(4).map { it.second })
        trial.verified()
        assertEquals(m, window.selectedBytes)
    }

    @Test fun aCheapSliceCannotHideExpensiveNeighbors() {
        for (cap in listOf(m/4, m)) {
            val window = steady(cap)
            val trial = window.begin(group)
            val pieces = trial.feed { at, n ->
                when {
                    n == cap -> 5000000L
                    (at / n) % 2 == 0 -> 100000L
                    else -> 2800000L
                }
            }
            assertEquals(listOf(cap,cap) + List(4) { cap / 4 } + cap, pieces.take(7).map { it.second })
            assertTrue(pieces.drop(6).all { it.second == cap })
            trial.verified()
            assertEquals(cap, window.selectedBytes)
        }
    }

    @Test fun twoCheapSlicesAtTheEndCannotQualifyAFourSliceWindow() {
        val window = steady()
        val len = group - m / 2
        val trial = window.begin(len)
        val pieces = trial.feed(len) { at, n ->
            if (at >= 5*m && n == m) 8000000L else normal(n)
        }
        assertEquals(listOf(m/4,m/4), pieces.takeLast(2).map { it.second })
        trial.verified()
        assertEquals(m, window.selectedBytes)
        assertEquals(m, window.begin(group).requestBytes)
    }

    @Test fun discardedCeilingSampleDoesNotMaskARealSlowdownOneTierBelow() {
        val window = steady()
        val first = window.begin(group)
        first.feed { _, n -> if (n > 65536) 10000000L else 100000L }
        first.verified()
        assertEquals(65536, window.selectedBytes)
        val trial = window.begin(group)
        val p = trial.feed { at, n ->
            when {
                at < 6 * m -> 100000L
                n == 16384 -> 200000L
                else -> 10000000L
            }
        }
        // The larger trial fits once. There is no second full observation.
        assertEquals(1, p.count { it.second == m })
        assertTrue(p.last().second < m)
        trial.verified()
        assertEquals(65536, window.selectedBytes)
        val last = window.begin(group)
        val sizes = last.feed { _, n -> if (n > 16384) 10000000L else 50000L }
        assertEquals(listOf(65536,65536,16384), sizes.take(3).map { it.second })
        assertTrue(sizes.drop(2).all { it.second == 16384 })
        last.verified()
        assertEquals(16384, window.selectedBytes)
    }

    @Test fun aReadOnlyLearnsFromThePreviousTailAfterTheCommandIsVerified() {
        for (cap in listOf(m/4, m)) {
            val window = LongTransferWindow(cap, output = false)
            val trial = window.begin(group)
            assertTrue(trial.testing)
            trial.feed { at, n ->
                if (at >= group - 2*cap) 9000000L else normal(n)
            }
            assertEquals(cap, window.begin(group).requestBytes)
            trial.verified()
            val next = window.begin(group)
            assertEquals(cap/4, next.requestBytes)
            next.feed { _, n -> if (n == cap) 9000000L else normal(n) }
            assertEquals(cap,window.selectedBytes)
            next.verified()
            assertEquals(cap/4,window.selectedBytes)
        }
    }

    @Test fun earlyInQueueFillsOnlyAfterItsFirstTimelyCompletion() {
        val window = LongTransferWindow(m, output = false)
        val pending = window.begin(group)
        assertTrue(pending.testing)
        pending.transferred(m, normal(m))
        assertFalse(pending.testing)
        pending.transferred(m, 7000000L)
        assertTrue(pending.testing)
        pending.transferred(m, normal(m))
        assertFalse(pending.testing)
        assertThrows(IllegalStateException::class.java) { pending.verified() }
        assertTrue(window.begin(group).testing)
        assertEquals(m,window.selectedBytes)
    }

    private inner class DelayedQueue(
        val cap: Int, val delayedCompletion: Boolean, val bad: Int = -1, val short: String = "",
    ) : BulkReadQueue, ReadClock {
        val source = ByteArray(group+31) { (it * 79 + it / 991).toByte() }
        private val buffers = ArrayDeque<ByteBuffer>()
        private var clock = 1000000L
        override val depth = minOf(4, 2*m/cap)
        var at = 0
        var status = 0
        var closed = false
        val sizes = mutableListOf<Int>()
        override fun nanos() = clock
        override fun enqueue(length: Int) {
            assertTrue(buffers.size < depth && !closed)
            if (length == 13) {
                assertTrue(buffers.isEmpty())
                assertEquals(group, at)
                status++
                buffers.add(ByteBuffer.allocate(if (short == "status") 12 else 13))
                return
            }
            assertTrue(length <= cap && length <= group-at && length % 512 == 0)
            sizes += length
            clock += if (!delayedCompletion && length > 65536) 7000000L else 20000L
            val data = ByteBuffer.allocate(length+7).apply {
                position(7)
                put(source, 31+at, length)
                position(7)
                if (bad in at until at+length) {
                    val i = 7+bad-at
                    put(i, (get(i).toInt() xor 1).toByte())
                }
                if (this@DelayedQueue.short == "data" && at == cap) limit(limit()-1)
            }
            buffers.add(data.asReadOnlyBuffer())
            at += length
        }
        override fun receive(timeoutMs: Int): ByteBuffer {
            val buf = buffers.removeFirst()
            clock += if (delayedCompletion && buf.remaining() > 65536) 7000000L else 50000L
            return buf
        }
        fun read(path: QueuedReadback) = path.compare(ReadbackComparator(),source,31,group,5000,ByteArray(13))
        override fun close() { buffers.clear(); closed = true }
    }

    @Test fun queueDrainsBeforeTestingAndSelectsOnlyAfterAnExactReadAndStatus() {
        for (cap in listOf(m,m/4)) for (late in listOf(false,true)) {
            val q = DelayedQueue(cap,late)
            QueuedReadback(q,cap,true,q).use {
                it.enableLongWindow()
                assertEquals(-1,q.read(it))
                assertEquals(group,q.sizes.sum())
                assertEquals(1,q.status)
                // The first completion is sampled before filling the queue.
                assertEquals(listOf(cap,cap), q.sizes.take(2))
                assertEquals(2, q.sizes.count { n -> n == cap })
                assertTrue(q.sizes.takeLast(4).all { n -> n == 65536 })
                assertEquals(cap,it.selectedBytes)
                it.verified(8000000L)
                assertEquals(65536,it.selectedBytes)
            }
            assertTrue(q.closed)
        }
    }

    @Test fun changingQueueSizesKeepsExactOffsetsAndNeverPromotesFailedReads() {
        for (bad in listOf(0, 2*m-1, 2*m, 2*m+m/4, 6*m-1, group-1)) {
            val q = DelayedQueue(m,false,bad)
            QueuedReadback(q,m,true,q).use {
                it.enableLongWindow()
                assertEquals(bad,q.read(it))
                assertEquals(group,q.at)
                assertEquals(1,q.status)
                assertThrows(IllegalStateException::class.java) { it.verified(0) }
                assertEquals(m,it.selectedBytes)
            }
        }
    }

    @Test fun shortDataOrStatusCannotTrainAQueuedRead() {
        for (point in listOf("data","status")) {
            val q = DelayedQueue(m,true,short=point)
            QueuedReadback(q,m,true,q).use {
                it.enableLongWindow()
                assertThrows(IOException::class.java) { q.read(it) }
                assertEquals(if (point == "data") 0 else 1,q.status)
                assertThrows(IllegalStateException::class.java) { it.verified(0) }
                assertEquals(m,it.selectedBytes)
            }
            assertTrue(q.closed)
        }
    }
}
