package io.github.gplaider.libusboid

import org.junit.Assert.*
import org.junit.Test

class LowerGroupTest {
    private companion object {
        const val M = 1048576
        const val LOW = M / 16
        const val MID = M / 8
        const val CAP = M * 2
        const val PAGE = M * 8
        const val COST = 8_000_000L
    }

    private fun fill(t: LongTransferWindow.Trial, count: Int, price: (Int) -> Long) {
        var left = count
        while (left > 0) {
            val n = minOf(left, t.requestBytes)
            assertTrue(n in 16384..CAP && n % 512 == 0)
            t.transferred(n, price(n))
            left -= n
        }
        assertEquals(0, left)
    }

    private fun ready(low: Long = 300_000L): LongTransferWindow {
        val input = LongTransferWindow(CAP, false)
        val initial = input.begin(PAGE)
        fill(initial, PAGE) { if (it <= LOW) low else COST }
        initial.verified()
        assertEquals(MID, input.begin(PAGE).requestBytes)
        return input
    }

    private fun first(t: LongTransferWindow.Trial, ns: Long = COST) {
        assertEquals(MID, t.requestBytes)
        t.transferred(MID, ns)
    }

    @Test fun freshGroupNeedsItsEntireVerifiedCommand() {
        val input = ready()
        val t = input.begin(PAGE)
        first(t)
        repeat(32) {
            assertTrue(t.testing || it > 0)
            assertEquals(LOW, t.requestBytes)
            t.transferred(LOW, if (it == 0) 300_000L else 180_000L)
        }
        assertEquals(LOW, t.requestBytes)
        assertThrows(IllegalStateException::class.java) { t.verified() }
        assertEquals(CAP, input.selectedBytes)
        assertEquals(MID, input.begin(PAGE).requestBytes)
        fill(t, PAGE - MID - CAP) { 180_000L }
        assertEquals(CAP, input.selectedBytes)
        t.verified()
        assertEquals(LOW, input.selectedBytes)
        assertThrows(IllegalStateException::class.java) { t.verified() }
    }

    @Test fun droppingAFullUnverifiedGroupDoesNotCommitOrConsume() {
        val input = ready()
        val t = input.begin(PAGE)
        first(t)
        fill(t, PAGE - MID) { 160_000L }
        assertEquals(CAP, input.selectedBytes)
        assertEquals(MID, input.begin(PAGE).requestBytes)
    }

    @Test fun oneNanosecondAboveTheEqualByteBudgetRejects() {
        for (extra in 0..1) {
            val input = ready()
            val t = input.begin(PAGE)
            first(t)
            t.transferred(LOW, 380_000L + extra)
            repeat(31) {
                assertEquals(LOW, t.requestBytes)
                t.transferred(LOW, 220_000L)
            }
            // 380000 + 31 * 220000 = 7200000, exactly 90% of the prior price.
            val expected = if (extra == 0) LOW else CAP
            assertEquals(expected, t.requestBytes)
            fill(t, PAGE - MID - CAP) { if (it == LOW) 180_000L else 850_000L }
            t.verified()
            assertEquals(expected, input.selectedBytes)
        }
    }

    @Test fun aLargeFirstPriceCannotBeHiddenAmongFastSamples() {
        for (extra in 0..1) {
            val t = ready().begin(PAGE)
            first(t)
            assertEquals(LOW, t.requestBytes)
            t.transferred(LOW, 450_000L + extra)
            assertEquals(if (extra == 0) LOW else CAP, t.requestBytes)
        }
    }

    @Test fun measuredDelayMustCarryAcrossBothSizes() {
        for (price in listOf(2_500_000L, 3_999_999L, 4_000_000L, 7_500_000L)) {
            val t = ready().begin(PAGE)
            first(t, price)
            assertEquals(if (price < COST / 2) CAP else LOW, t.requestBytes)
        }
    }

    @Test fun doNotStartOnAnIncompleteTail() {
        for (length in listOf(CAP, CAP + MID - 512, CAP + MID)) {
            val t = ready().begin(length)
            first(t)
            assertEquals(if (length < CAP + MID) CAP else LOW, t.requestBytes)
        }
    }

    @Test fun severeDelayTakesPriorityAtBothSizes() {
        for (early in listOf(true, false)) {
            val input = ready()
            val t = input.begin(PAGE)
            first(t, if (early) 100_000_000L else COST)
            if (!early) t.transferred(LOW, 100_000_000L)
            assertEquals(16384, t.requestBytes)
            fill(t, PAGE - MID - if (early) 0 else LOW) { 300_000L }
            assertEquals(CAP, input.selectedBytes)
            t.verified()
            assertEquals(16384, input.selectedBytes)
        }
    }

    @Test fun costlyRejectedMiddleTierBuysTimeBeforeAnotherLargeTrial() {
        for (cost in listOf(2_500_000L, COST)) {
            val input = ready(170_000L)
            assertEquals(LOW, input.selectedBytes)
            val page = input.begin(PAGE)
            first(page, cost)
            fill(page, PAGE - MID) { 170_000L }
            page.verified()
            repeat(2) {
                val t = input.begin(PAGE)
                assertEquals(LOW, t.requestBytes)
                fill(t, PAGE) { 170_000L }
                t.verified()
            }
            assertEquals(CAP, input.begin(PAGE).requestBytes)
        }
    }
}
