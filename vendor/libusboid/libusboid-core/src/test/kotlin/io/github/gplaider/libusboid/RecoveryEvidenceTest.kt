package io.github.gplaider.libusboid

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RecoveryEvidenceTest {
    private val m = 1048576
    private val batch = 8 * m

    private fun LongTransferWindow.Trial.runData(
        total: Int = batch,
        sample: (Int, Int) -> Long,
    ): List<Int> {
        var pos = 0
        val sizes = mutableListOf<Int>()
        while (pos < total) {
            val bytes = minOf(total - pos, requestBytes)
            sizes.add(bytes)
            transferred(bytes, sample(pos, bytes))
            pos += bytes
        }
        assertEquals(total, sizes.sum())
        return sizes
    }

    private fun openingCost(at: Int, bytes: Int): Long = when {
        bytes < m -> 270000L
        at == 0 || at == 4*m -> 12000000L
        else -> 800000L
    }

    @Test fun repeatAtStartupNeedsTheWholeWindowAndAVerifiedCommand() {
        val window = LongTransferWindow(m, false)
        val trial = window.begin(batch)
        val parts = trial.runData(sample = ::openingCost)
        assertEquals(List(5) { m }, parts.take(5))
        assertTrue(parts.drop(5).all { it == m/4 })
        assertEquals(m, window.selectedBytes)
        assertEquals(m, window.begin(batch).requestBytes)
        trial.verified()
        assertEquals(m/4, window.selectedBytes)
        repeat(2) {
            val hold = window.begin(batch)
            assertTrue(hold.runData { _,_ -> 270000 }.all { it == m/4 })
            hold.verified()
        }
        val upgrade = window.begin(batch)
        assertEquals(m, upgrade.requestBytes)
        val recovered = upgrade.runData { at,_ -> if (at == 6*m) 12000000L else 800000L }
        assertTrue(recovered.all { it == m })
        upgrade.verified()
        assertEquals(m, window.selectedBytes)
    }

    @Test fun unrelatedPausesDoNotCountAsAnOpeningPair() {
        for (kind in listOf("different", "late", "isolated")) {
            val window = LongTransferWindow(m, false)
            val trial = window.begin(batch)
            val sizes = trial.runData { at,_ ->
                when {
                    at == (if (kind=="late") m else 0) -> 12000000L
                    at == 4*m && kind=="different" -> 16000000L
                    at == 5*m && kind=="late" -> 12000000L
                    else -> 800000L
                }
            }
            assertEquals(List(8) { m }, sizes)
            trial.verified()
            assertEquals(m, window.selectedBytes)
        }
    }

    @Test fun twoCheapQuartersOrAnExpensiveNeighborCannotKeepAStartupDrop() {
        for (n in listOf(batch, 5*m + m/2)) {
            val window = LongTransferWindow(m, false)
            val trial = window.begin(n)
            val sizes = trial.runData(n) { at, bytes ->
                if (at == 5*m + m/2) 8000000L else openingCost(at,bytes)
            }
            assertEquals(m/4, sizes[5])
            trial.verified()
            assertEquals(m, window.selectedBytes)
        }
    }

    @Test fun oldStableSizesAreRetainedWhenSmallTrafficRemainsCheapOrTooShort() {
        for (cap in listOf(m,m/4)) {
            for (n in listOf(batch,3*m)) {
                val window = reduced(cap)
                val trial = window.begin(n)
                trial.runData(n) { _,_ -> if (n==batch) 1000000L else 1750000L }
                trial.verified()
                assertEquals(cap/4,window.selectedBytes)
                assertEquals(cap/4,window.begin(batch).requestBytes)
            }
        }
    }

    @Test fun expensiveSustainedSmallTrafficCanTestTheCeilingAfterVerificationOnly() {
        for (cap in listOf(m,m/4)) {
            val window = reduced(cap)
            val trial = window.begin(batch)
            // Below a single-portion stall threshold but 7 ms at full size.
            assertTrue(trial.runData { _,_ -> 1750000L }.all { it == cap/4 })
            assertEquals(cap/4, window.begin(batch).requestBytes)
            trial.verified()
            assertEquals(cap/4, window.selectedBytes)
            val larger = window.begin(batch)
            assertEquals(cap, larger.requestBytes)
            larger.runData { _,_ -> 800000L }
            assertEquals(cap/4, window.selectedBytes)
            larger.verified()
            assertEquals(cap, window.selectedBytes)
        }
    }

    @Test fun threeSpacedEventsCanSpanSeveralVerifiedCommands() {
        val window = LongTransferWindow(m, false)
        repeat(5) { step ->
            val trial = window.begin(batch)
            val sizes = trial.runData { at,bytes ->
                when {
                    bytes<m -> 270000L
                    step%2==0 && at==m -> 12800000L
                    else -> 800000L
                }
            }
            if (step<4) assertEquals(List(8) { m }, sizes)
            assertEquals(m,window.selectedBytes)
            trial.verified()
        }
        assertEquals(m/4,window.selectedBytes)
    }

    private fun reduced(cap: Int): LongTransferWindow {
        val window = LongTransferWindow(cap, false)
        window.begin(batch).apply {
            runData { _,bytes -> if (bytes==cap) 8000000L else 270000L }
            verified()
        }
        assertEquals(cap/4,window.selectedBytes)
        return window
    }
}
