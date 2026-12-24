package io.github.gplaider.libusboid

import org.junit.Assert.*
import org.junit.Test

class GroupedLatencyTest {
    private val batch = 2097152
    private fun fresh(cap: Int) = AdaptiveWriteWindow(512, cap, true, true, true)

    /** Timings are deterministic. Every sample covers new data inside one real command. */
    private fun runProbe(window: AdaptiveWriteWindow, cost: (Int) -> Long) {
        val trial = checkNotNull(window.initialProbe(batch, 512))
        var left = batch
        var elapsed = 0L
        while (left > 0) {
            val n = minOf(trial.requestBytes, left)
            val ns = cost(n)
            elapsed += ns
            trial.transferred(n, ns)
            left -= n
        }
        window.acknowledged(trial, elapsed)
        assertNull(window.initialProbe(batch, 512))
        window.batchVerified()
    }

    @Test fun latePerCallDelayDoesNotTriggerAChainOfSmallerSlowerRequests() {
        for (cap in listOf(262144, 1048576)) {
            val w = fresh(cap)
            runProbe(w) { 310000 + it.toLong() / 2 }
            repeat(2) {
                w.completed(batch, if (cap == 262144) 39000000L else 11000000L)
                assertEquals(cap, w.requestBytes)
                assertNull(w.initialProbe(batch,512))
                w.batchVerified()
            }
            runProbe(w) { 310000 + it.toLong() / 2 + if (it > 16384) 4000000 else 0 }
            assertEquals(cap, w.requestBytes)
            assertEquals(batch, w.commandBytes)
            assertNull(w.initialProbe(batch, 512))
        }
    }

    @Test fun sustainedSizeSpecificSlowdownSelectsMeasuredAlternativeAndRecovers() {
        for (cap in listOf(262144, 1048576)) {
            val w = fresh(cap)
            runProbe(w) { 200000 + it.toLong() / 2 }
            repeat(2) { w.completed(batch, 70000000); w.batchVerified() }
            runProbe(w) { 200000 + it.toLong() / 2 + if (it > cap / 4) 6500000 else 0 }
            assertEquals(cap / 4, w.requestBytes)
            assertEquals(batch, w.commandBytes)
            runProbe(w) { 200000 + it.toLong() / 2 }
            assertEquals(cap, w.requestBytes)
            assertNull(w.initialProbe(batch, 512))
        }
    }

    @Test fun persistentIntermediateOptimumSurvivesRechecksAndLaterRecovery() {
        for (cap in listOf(262144, 1048576)) {
            for (crossover in listOf(65536, 262144).filter { it < cap }) {
                val w = fresh(cap)
                val cost: (Int) -> Long = { 150000 + it.toLong() / 2 + if (it > crossover) 6200000 else 0 }
                repeat(15) {
                    if (w.initialProbe(batch, 512) != null) {
                        runProbe(w, cost)
                    } else {
                        w.completed(batch, cost(w.requestBytes) * (batch / w.requestBytes))
                        w.batchVerified()
                    }
                    assertEquals(crossover, w.requestBytes)
                    assertEquals(batch, w.commandBytes)
                }
                repeat(20) {
                    if (w.initialProbe(batch, 512) != null) runProbe(w) { 150000 + it.toLong() / 2 }
                    else {
                        w.completed(batch, 2000000)
                        w.batchVerified()
                    }
                }
                assertEquals(cap, w.requestBytes)
            }
        }
    }

    @Test fun twoSlowPortionsCanTriggerAnEarlierVerifiedTrial() {
        for (cap in listOf(262144, 1048576)) {
            val w = fresh(cap)
            runProbe(w) { 180000 + it.toLong() / 2 }
            assertEquals(cap, w.requestBytes)
            val ns = 4500000L
            w.completed(batch, (batch / cap) * ns, fastestOutNs = ns)
            assertEquals(cap, w.requestBytes)
            assertNull(w.initialProbe(batch,512))
            w.batchVerified()
            assertEquals(cap, w.requestBytes)
            val sizes = mutableListOf<Int>()
            runProbe(w) {
                sizes.add(it)
                180000 + it.toLong() / 2 + if (it > cap / 4) 6500000 else 0
            }
            assertFalse(sizes.contains(cap))
            assertEquals(cap / 4, w.requestBytes)
            assertNull(w.initialProbe(batch,512))
        }
    }

    @Test fun aFastPortionOrPartialBatchKeepsTheUsualJitterGuard() {
        val w = fresh(1048576)
        runProbe(w) { 180000 + it.toLong() / 2 }
        w.completed(batch/2, 9000000L, fastestOutNs = 8900000)
        w.batchVerified()
        assertNull(w.initialProbe(batch,512))
        w.completed(batch, 11000000L, fastestOutNs = 700000L)
        w.batchVerified()
        assertNull(w.initialProbe(batch,512))
        w.completed(batch, 1700000L, fastestOutNs = 680000L)
        w.batchVerified()
        assertNull(w.initialProbe(batch,512))
        assertEquals(1048576, w.requestBytes)
    }

    @Test fun oneOutlierDoesNotReduceTheCeilingAndHardStallsBackOff() {
        val w = fresh(1048576)
        runProbe(w) { 200000 + it.toLong() / 2 }
        repeat(5) {
            w.completed(batch, if (it % 2 == 0) 10000000L else 1700000L)
            w.batchVerified()
            assertEquals(1048576, w.requestBytes)
            assertNull(w.initialProbe(batch,512))
        }
        w.completed(batch, 900000000L)
        w.batchVerified()
        assertTrue(w.requestBytes < 1048576)
        assertNull(w.initialProbe(batch,512))
    }
}
