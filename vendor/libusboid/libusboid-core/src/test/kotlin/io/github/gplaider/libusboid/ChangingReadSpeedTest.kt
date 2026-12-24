package io.github.gplaider.libusboid

import java.nio.ByteBuffer
import java.util.ArrayDeque
import org.junit.Assert.*
import org.junit.Test

class ChangingReadSpeedTest {
    private companion object {
        const val M = 1048576
        const val SMALL = M / 4
    }

    private class ClockedQueue(
        val delays: String, val bad: Int = -1, override val depth: Int = 2,
    ) : BulkReadQueue, ReadClock {
        val source = ByteArray((if (delays == "rate") 24 else 8) * M + 31) { (it * 79 + it / 991).toByte() }
        private val pending = ArrayDeque<ByteBuffer>()
        private var clock = 10000000L
        private var received = 0
        var submitted = 0
        val requests = mutableListOf<Int>()
        override fun nanos() = clock
        override fun enqueue(length: Int) {
            assertTrue(pending.size < depth)
            if (length == 13) {
                assertTrue(pending.isEmpty())
                pending.add(ByteBuffer.allocate(length))
                return
            }
            requests += length
            clock += when {
                delays == "rate" && submitted >= 6*M -> 300000L + 8000000L * length / M
                delays == "submit" && length == M -> 4500000L
                delays == "once" && requests.size == 1 -> 80000000L
                delays == "same" && requests.size == 1 -> 4500000L
                delays == "all" -> 4500000L
                else -> 50000L
            }
            val part = ByteBuffer.allocate(length + 7)
            part.position(7)
            part.put(source, 31 + submitted, length)
            if (bad in submitted until submitted + length) {
                val at = bad - submitted + 7
                part.put(at, (part.get(at).toInt() xor 1).toByte())
            }
            part.position(7)
            pending.add(part.asReadOnlyBuffer())
            submitted += length
        }
        override fun receive(timeoutMs: Int): ByteBuffer {
            val next = pending.removeFirst()
            clock += when {
                delays == "complete" && next.remaining() == M -> 4500000L
                delays == "same" && received == 0 -> 4500000L
                else -> 75000L
            }
            received += next.remaining()
            return next
        }
        override fun close() { assertTrue(pending.isEmpty()) }

        fun run(read: QueuedReadback, count: Int = 8*M): Int =
            read.compare(ReadbackComparator(true), source, 31 + submitted, count, 5000, ByteArray(13))
    }

    @Test fun proportionalSlowdownInLastTwoPortionsDoesNotCauseFurtherDownshifts() {
        val q = ClockedQueue("rate")
        QueuedReadback(q, M, true, q).use { path ->
            assertEquals(-1, q.run(path))
            assertEquals(List(8) { M }, q.requests)
            path.verified(5500000L)
            assertEquals(-1, q.run(path))
            assertEquals(SMALL, q.requests[8])
            assertEquals(M, path.selectedBytes)
            path.verified(17100000L)
            val split = q.requests.size
            assertEquals(-1, q.run(path))
            assertEquals(List(8) { M }, q.requests.drop(split))
            assertEquals(24*M, q.submitted)
        }
    }

    @Test fun isolatedStallsDoNotSplitAnExtendedRead() {
        for (kind in listOf("none", "once", "same")) {
            val q = ClockedQueue(kind)
            QueuedReadback(q, M, true, q).use { path ->
                assertEquals(-1, q.run(path))
                assertEquals(List(8) { M }, q.requests)
                assertEquals(M, path.selectedBytes)
            }
        }
    }

    @Test fun smallerRequestsOnlyWinAfterAllPendingPortionsAndGoodStatus() {
        for (depth in listOf(2, 4)) for (kind in listOf("submit", "complete", "all")) {
            val q = ClockedQueue(kind, depth = depth)
            QueuedReadback(q, M, true, q).use { path ->
                assertEquals(-1, q.run(path))
                val initial = if (kind == "complete") depth + 1 else 2
                assertEquals(List(initial) { M }, q.requests.take(initial))
                assertEquals(SMALL, q.requests[initial])
                assertEquals(M, path.selectedBytes)
                assertEquals(8 * M, q.submitted)
                assertTrue(q.requests.drop(initial + 1).all {
                    if (kind == "all") it == M || it == 3*SMALL else it == SMALL
                })
                path.verified(8000000L)
                assertEquals(if (kind == "all") M else SMALL, path.selectedBytes)
            }
        }
    }

    @Test fun changingSizesPreservesTheFirstBadByteAndDrainsTheCommand() {
        for (bad in listOf(0, 2*M - 1, 2*M, 2*M + SMALL, 7*M + 19, 8*M - 1)) {
            val q = ClockedQueue("submit", bad)
            QueuedReadback(q, M, true, q).use { path ->
                assertEquals(bad, q.run(path))
                assertEquals(8 * M, q.submitted)
                assertEquals(M, path.selectedBytes)
            }
        }
    }

    @Test fun slowPortionsInAShorterCommandScheduleOneTrialWithoutChangingItsSize() {
        val q = ClockedQueue("submit")
        QueuedReadback(q, M, true, q).use { path ->
            assertEquals(-1, q.run(path, 2*M))
            assertEquals(listOf(M, M), q.requests)
            path.verified(9100000L)
            assertEquals(-1, q.run(path, 2*M))
            assertEquals(List(8) { SMALL }, q.requests.drop(2))
            path.verified(1800000L)
            assertEquals(SMALL, path.selectedBytes)
        }
    }

    @Test fun oneStartupPauseNeverChangesTheNextReadOrSchedulesATrial() {
        for (kind in listOf("once", "same")) {
            val q = ClockedQueue(kind)
            QueuedReadback(q, M, true, q).use { path ->
                assertEquals(-1, q.run(path,2*M))
                path.verified(80000000L)
                assertEquals(-1, q.run(path,2*M))
                path.verified(1200000L)
                assertEquals(List(4) { M }, q.requests)
                assertEquals(M, path.selectedBytes)
            }
        }
    }
}
