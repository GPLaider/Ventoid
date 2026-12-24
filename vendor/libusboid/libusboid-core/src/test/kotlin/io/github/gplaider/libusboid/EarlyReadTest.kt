package io.github.gplaider.libusboid

import org.junit.Assert.*
import org.junit.Test

class EarlyReadTest {
    private companion object {
        const val M = 1_048_576
        const val LOW = M / 16
        const val MID = M / 8
        const val FULL = 2 * M
        const val PAGE = 8 * M
        const val PENALTY = 8_000_000L
    }

    private fun page(
        trial: LongTransferWindow.Trial,
        length: Int = PAGE,
        price: (Int) -> Long,
    ): List<Int> {
        val sizes = mutableListOf<Int>()
        var left = length
        while (left > 0) {
            val n = minOf(left, trial.requestBytes)
            sizes += n
            trial.transferred(n, price(n))
            left -= n
        }
        assertEquals(length, sizes.sum())
        return sizes
    }

    private fun first(input: LongTransferWindow, low: Long) =
        input.begin(PAGE).also { t ->
            val sizes = page(t) { if (it <= LOW) low else PENALTY }
            assertEquals(listOf(FULL, M / 2, M / 4, LOW), sizes.take(4))
            assertFalse(MID in sizes)
        }

    @Test fun unconfirmedReadCannotScheduleOrConsumeAnEarlyTrial() {
        val input = LongTransferWindow(FULL, false)
        val provisional = first(input, 300_000)
        assertEquals(FULL, input.begin(PAGE).requestBytes)
        provisional.verified()
        assertEquals(FULL, input.selectedBytes)
        val isolated = input.begin(PAGE)
        assertEquals(MID, isolated.requestBytes)
        isolated.transferred(MID, 140_000)
        assertEquals(FULL, input.selectedBytes)
        assertThrows(IllegalStateException::class.java) { isolated.verified() }
        assertEquals(MID, input.begin(PAGE).requestBytes)
    }

    @Test fun earlierTrialWorksAcrossBothReadCommandLengths() {
        for (length in listOf(PAGE, 3 * PAGE)) {
            val input = LongTransferWindow(FULL, false)
            first(input, 300_000).verified()
            val next = input.begin(length)
            val sizes = page(next, length) { if (it <= MID) 140_000 else PENALTY }
            assertEquals(List(length / MID) { MID }, sizes)
            assertEquals(FULL, input.selectedBytes)
            next.verified()
            assertEquals(MID, input.selectedBytes)
        }
    }

    @Test fun breakEvenUsesTheCostOfSixtyFourSavedRequests() {
        for (cost in listOf(124_999L, 125_000L, 125_001L)) {
            val input = LongTransferWindow(FULL, false)
            first(input, cost).verified()
            assertEquals(LOW, input.selectedBytes)
            assertEquals(if (cost >= 125_000L) MID else LOW, input.begin(PAGE).requestBytes)
        }
    }

    @Test fun losingTheFirstEarlyTrialCannotPersistAtTheLargerSize() {
        val input = LongTransferWindow(FULL, false)
        first(input, 170_000L).verified()
        val attempt = input.begin(PAGE)
        val sizes = page(attempt) { if (it > LOW) PENALTY else 170_000L }
        assertEquals(1, sizes.count { it == MID })
        attempt.verified()
        assertEquals(LOW, input.selectedBytes)
        assertEquals(LOW, input.begin(PAGE).requestBytes)
    }

    @Test fun acceptingTheLargerSizeRequiresAnotherGoodSample() {
        val input = LongTransferWindow(FULL, false)
        first(input, 170_000L).verified()
        val attempt = input.begin(PAGE)
        var sent = 0
        val sizes = page(attempt) { if (sent++ == 0) 100_000L else 600_000L }
        assertEquals(MID, sizes.first())
        attempt.verified()
        assertEquals(LOW, input.selectedBytes)
    }
}
