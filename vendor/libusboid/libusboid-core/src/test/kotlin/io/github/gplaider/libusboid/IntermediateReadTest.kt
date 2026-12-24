package io.github.gplaider.libusboid

import org.junit.Assert.*
import org.junit.Test

class IntermediateReadTest {
    private companion object {
        const val M = 1048576
        const val LIMIT = 2 * M
        const val PAGE = 8 * M
        const val LOW = M / 16
        const val MID = M / 8
    }

    private fun page(
        window: LongTransferWindow,
        bytes: Int = PAGE,
        commit: Boolean = true,
        timing: (Int) -> Long,
    ): List<Int> {
        val initial = window.selectedBytes
        val trial = window.begin(bytes)
        val requests = mutableListOf<Int>()
        var left = bytes
        while (left > 0) {
            val n = minOf(trial.requestBytes, left)
            requests += n
            trial.transferred(n, timing(n))
            left -= n
            assertEquals(initial, window.selectedBytes)
        }
        if (commit) trial.verified()
        assertEquals(bytes, requests.sum())
        return requests
    }

    private fun limited(n: Int) = if (n > MID) 15_000_000L else 150_000L

    @Test fun shortImagesDoNotPayExtraForIntermediateRead() {
        val input = LongTransferWindow(LIMIT, false)
        repeat(6) {
            assertFalse(MID in page(input, timing = ::limited))
            assertEquals(LOW, input.selectedBytes)
        }
        assertFalse(MID in page(input, 3 * PAGE, timing = ::limited))
        assertFalse(MID in page(input, 3 * PAGE, timing = ::limited))
        assertEquals(LOW, input.selectedBytes)
        assertEquals(MID, input.begin(PAGE).requestBytes)
    }

    @Test fun unverifiedIntermediateProbeCannotPublishOrConsumeTheDecision() {
        val input = LongTransferWindow(LIMIT, false)
        repeat(12) { page(input, timing = ::limited) }
        val unfinished = input.begin(PAGE)
        assertEquals(MID, unfinished.requestBytes)
        unfinished.transferred(MID, limited(MID))
        assertThrows(IllegalStateException::class.java) { unfinished.verified() }
        assertEquals(LOW, input.selectedBytes)
        assertEquals(MID, page(input, commit = false, timing = ::limited).first())
        assertEquals(LOW, input.selectedBytes)
        assertEquals(MID, page(input, timing = ::limited).first())
        assertEquals(MID, input.selectedBytes)
        repeat(6) { page(input, timing = ::limited) }
        assertEquals(MID, input.selectedBytes)
    }

    @Test fun aLongerReadStillNeedsIndependentConfirmation() {
        val input = LongTransferWindow(LIMIT, false)
        repeat(12) { page(input, timing = ::limited) }
        var count = 0
        val requests = page(input) { n ->
            if (n == MID && count++ == 0) 150_000L else 500_000L
        }
        assertEquals(MID, requests.first())
        assertEquals(LOW, input.selectedBytes)
    }

    @Test fun losingIntermediateRequestIsNotRepeatedEveryPage() {
        val input = LongTransferWindow(LIMIT, false)
        repeat(12) { page(input, timing = ::limited) }
        val attempts = (1..6).flatMap {
            page(input) { n -> if (n > LOW) 16_000_000L else 150_000L }
        }
        assertEquals(1, attempts.count { it == MID })
        assertEquals(LOW, input.selectedBytes)
    }

    @Test fun aChangingLimitStillFallsBackAfterTheMiddleSizeWins() {
        val input = LongTransferWindow(LIMIT, false)
        repeat(13) { page(input, timing = ::limited) }
        assertEquals(MID, input.selectedBytes)
        val reduced = page(input) { n -> if (n > LOW) 160_000_000L else 100_000L }
        assertTrue(reduced.drop(1).all { it == M / 64 })
        assertEquals(M / 64, input.selectedBytes)
        assertNotEquals(MID, input.begin(PAGE).requestBytes)
    }

    @Test fun isolatedOverheadCanNoLongerBlockRecoveryForever() {
        val input = LongTransferWindow(LIMIT, false)
        input.suggestSmallRead()
        var probes = 0
        repeat(12) {
            page(input) { n ->
                if (n == LIMIT) { probes++; 1_050_000L } else 125_000L
            }
            if (probes in 1..3) assertEquals(M / 4, input.selectedBytes)
        }
        assertTrue(probes >= 4)
        assertEquals(LIMIT, input.selectedBytes)
    }

    @Test fun anExpensiveLargeTrialNeverGetsTheOverlapAllowance() {
        val input = LongTransferWindow(LIMIT, false)
        input.suggestSmallRead()
        var probes = 0
        repeat(48) {
            page(input) { n ->
                if (n == LIMIT) { probes++; 3_120_000L } else 375_000L
            }
            assertEquals(M / 4, input.selectedBytes)
        }
        assertTrue(probes > 4)
    }

    @Test fun longPlateauCanReopenTheSearchWithoutASecondSpeedChange() {
        val input = LongTransferWindow(LIMIT, false)
        repeat(14) { page(input) { 12_000_000L } }
        assertEquals(LIMIT, input.selectedBytes)
        var reduced = false
        repeat(21) {
            page(input) { n -> if (n >= LIMIT) 12_000_000L else 280_000L }
            reduced = reduced || input.selectedBytes < LIMIT
        }
        assertTrue(reduced)
    }

    @Test fun intermediateSearchIsReadOnly() {
        val output = LongTransferWindow(4 * M, true)
        repeat(32) {
            assertFalse(MID in page(output, timing = ::limited))
        }
    }
}
