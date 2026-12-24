package io.github.gplaider.libusboid

import java.nio.ByteBuffer
import java.util.ArrayDeque
import org.junit.Assert.*
import org.junit.Test

class QueuedReadWindowTest {
    @Test fun longReadPrefixAlsoRechecksAtNextVerifiedBoundary() {
        val policy = QueuedReadWindow(1048576)
        policy.verified(12300000L, 0, repeated = true, sampled = true, longRead = true)
        assertEquals(262144, policy.prefix)
        policy.verified(4000000L, 250000L, longRead = true)
        assertEquals(262144, policy.selectedBytes)
        assertEquals(1048576, policy.prefix)
        policy.verified(2200000L, 800000L, longRead = true)
        assertEquals(1048576, policy.selectedBytes)
        assertEquals(0, policy.prefix)
    }

    @Test fun proportionalWaitDoesNotCascadeToSmallRequests() {
        for (prefix in listOf(2000000L, 2400000L, 3000000L)) {
            val policy = QueuedReadWindow(1048576)
            policy.verified(17500000L, 0)
            assertEquals(262144, policy.prefix)
            policy.verified(18000000L, prefix)
            assertEquals(0, policy.prefix)
            assertEquals(1048576, policy.selectedBytes)
            // A real recovery clears the cooldown. A subsequent request
            // size threshold must still be discovered.
            policy.verified(1300000L, 0)
            policy.verified(10000000L, 0, repeated = true)
            assertEquals(262144, policy.prefix)
            policy.verified(12100000L, 4500000L)
            assertEquals(65536, policy.prefix)
            policy.verified(5700000L, 120000L)
            assertEquals(65536, policy.selectedBytes)
        }
    }

    @Test fun slowPrefixAndWholeBatchMustBothWin() {
        val w = QueuedReadWindow(1048576)
        w.verified(13000000L, 0)
        assertEquals(262144, w.prefix)
        assertEquals(262144, w.remainder(300000L))
        assertEquals(1048576, w.selectedBytes)
        w.verified(12500000L, 300000L)
        assertEquals(1048576, w.selectedBytes)
        assertEquals(65536, w.prefix)
        w.verified(14000000L, 5000000L)
        repeat(60) {
            w.verified(13000000L, 0)
            assertEquals(0, w.prefix)
        }
    }

    @Test fun smallerCandidateCanWinAndLaterRecover() {
        val w = QueuedReadWindow(1048576)
        w.verified(12000000L, 0)
        w.verified(3000000L, 300000L)
        assertEquals(262144, w.selectedBytes)
        repeat(4) { w.verified(3200000L, 0) }
        assertEquals(1048576, w.prefix)
        assertEquals(262144, w.remainder(6000000L))
        w.verified(11000000L, 6000000L)
        assertEquals(262144, w.selectedBytes)
        repeat(8) { w.verified(3200000L, 0) }
        assertEquals(1048576, w.prefix)
        assertEquals(1048576, w.remainder(950000L))
        w.verified(2200000L, 950000L)
        assertEquals(1048576, w.selectedBytes)
    }

    @Test fun jitterDoesNotChangeReadLimits() {
        val w = QueuedReadWindow(262144)
        w.verified(3000000L, 0)
        repeat(40) {
            w.verified(if (it % 2 == 0) 50000000L else 3000000L, 0)
            assertEquals(0, w.prefix)
            assertEquals(262144, w.selectedBytes)
        }
        repeat(2) { w.verified(65000000L, 0) }
        assertEquals(65536, w.prefix)
        w.verified(66000000L, 5000000L)
        assertEquals(16384, w.prefix)
        w.verified(66000000L, 5000000L)
        assertEquals(0, w.prefix)
        assertEquals(262144, w.selectedBytes)
    }

    @Test fun leadingSamplesConsumeOnlyFreshBytesAndPreserveTailOffsets() {
        for (cap in listOf(1048576, 262144)) {
            val data = ByteArray(2097152 + 17) { (it * 7 + it / 131).toByte() }
            var sent = 0
            val sizes = mutableListOf<Int>()
            val pending = ArrayDeque<ByteBuffer>()
            val q = object : BulkReadQueue {
                override val depth = 2
                override fun enqueue(length: Int) {
                    sizes += length
                    if (length == 13) {
                        assertTrue(pending.isEmpty())
                        pending.addLast(ByteBuffer.allocate(13))
                    } else {
                        val buf = ByteBuffer.allocate(length + 5)
                        buf.position(5)
                        buf.put(data, sent + 17, length)
                        buf.position(5)
                        pending.addLast(buf)
                        sent += length
                    }
                    assertTrue(pending.size <= depth)
                }
                override fun receive(timeoutMs: Int): ByteBuffer = pending.removeFirst()
                override fun close() = Unit
            }
            QueuedReadback(q, cap, true, ReadClock { 0L }).use { active ->
                val cmp = ReadbackComparator(true)
                fun compare(expected: ByteArray, length: Int): Int {
                    sizes.clear()
                    sent = 0
                    return active.compare(cmp, expected, 17, length, 5000, ByteArray(13))
                }
                // For a monitored 1 MiB queue, an isolated pause in the
                // full command time needs a second slow verified command.
                repeat(if (cap == 1048576) 2 else 1) {
                    assertEquals(-1, compare(data, 2097152))
                    active.verified(65000000L)
                }
                assertEquals(-1, compare(data, 512))
                assertEquals(listOf(512, 13), sizes)
                val changed = data.copyOf()
                changed[changed.lastIndex]++
                assertEquals(2097151, compare(changed, 2097152))
                assertEquals(cap / 4, sizes.first())
                assertEquals(13, sizes.last())
                assertEquals(2097152, sent)
                assertEquals(cap, active.selectedBytes)
                assertTrue(pending.isEmpty())
                assertEquals(-1, compare(data, 2097152))
                assertEquals(cap / 4, sizes.first())
            }
        }
    }

    @Test fun aLongCommandRechecksTheCeilingOnceAndBacksOffIfStillSlow() {
        for (recovered in listOf(true, false)) {
            val policy = QueuedReadWindow(1048576)
            policy.verifiedTrial(13000000, 2100000, 225000)
            assertEquals(262144, policy.selectedBytes)
            assertEquals(1048576, policy.prefix)
            val nextCost = if (recovered) 680000L else 5300000L
            val desired = if (recovered) 1048576 else 262144
            assertEquals(desired, policy.remainder(nextCost))
            policy.verified(if (recovered) 1450000L else 3800000L, nextCost)
            assertEquals(desired, policy.selectedBytes)
            repeat(7) {
                policy.verified(2000000, 0)
                assertEquals(0, policy.prefix)
            }
            policy.verified(2000000, 0)
            assertEquals(if (recovered) 0 else 1048576, policy.prefix)
        }
    }
}
