package io.github.gplaider.libusboid

import org.junit.Assert.*
import org.junit.Test

class DirectStepTest {
    private companion object {
        const val M = 1048576
        const val FIRST = 16384
        const val SMALL = M / 4
        const val PAGE = 8 * M
        const val OUT = 4 * M
        const val IN = 2 * M
    }

    private fun LongTransferWindow.Trial.consume(size: Int, ns: Long) {
        assertEquals(size, requestBytes)
        transferred(size, ns)
    }

    @Test fun cheapSeriesAfterTwoSimilarDelaysCanSuggestOnlyTheFirstComparison() {
        for (delay in listOf(20_000_001L, 36_000_000L, 96_000_000L)) {
            val out = LongTransferWindow(OUT, output = true)
            val write = out.begin(PAGE)
            write.consume(FIRST, 50_000L)
            write.consume(OUT, delay)
            write.consume(M, delay)
            repeat(11) {
                write.consume(SMALL, 260_000L)
                assertFalse(write.suggestsSmallRead())
            }
            assertEquals(SMALL, write.requestBytes)
            assertThrows(IllegalStateException::class.java) { write.verified() }
            write.transferred(SMALL - FIRST, 230_000L)
            assertTrue(write.suggestsSmallRead())
            assertEquals(FIRST, out.selectedBytes)
            val input = LongTransferWindow(IN, output = false)
            input.suggestSmallRead()
            repeat(4) { batch ->
                val read = input.begin(PAGE)
                repeat(32) {
                    read.consume(SMALL, 260_000L)
                    assertFalse(read.suggestsSmallRead())
                    assertEquals(if (batch == 0) IN else SMALL, input.selectedBytes)
                }
                read.verified()
                if (batch == 0) write.verified()
                assertEquals(SMALL, out.selectedBytes)
                assertEquals(SMALL, input.selectedBytes)
            }
            input.suggestSmallRead()
            assertEquals(IN, input.begin(PAGE).requestBytes)
            assertFalse(write.suggestsSmallRead())
        }
    }

    @Test fun discardedTrialDoesNotPublishMeasurementsOrLendTheHintToAnotherCommand() {
        val input = LongTransferWindow(IN, output = false)
        input.suggestSmallRead()
        val attempt = input.begin(PAGE)
        repeat(32) { attempt.consume(SMALL, 260_000L) }
        assertEquals(IN, input.selectedBytes)
        assertEquals(IN, input.begin(PAGE).requestBytes)
        val out = LongTransferWindow(OUT, output = true)
        out.suggestSmallRead()
        assertEquals(FIRST, out.begin(PAGE).requestBytes)
        for (size in listOf(4 * M, PAGE - 512, 3 * PAGE)) {
            val read = LongTransferWindow(IN, output = false)
            read.suggestSmallRead()
            assertEquals(IN, read.begin(size).requestBytes)
            assertEquals(IN, read.begin(PAGE).requestBytes)
        }
        for (limit in listOf(SMALL, M)) {
            val read = LongTransferWindow(limit, output = false)
            read.suggestSmallRead()
            assertEquals(limit, read.begin(PAGE).requestBytes)
        }
    }

    @Test fun aProportionalDelayDefersTheNextTestUntilTheWriteIsVerified() {
        val out = LongTransferWindow(OUT, output = true)
        val write = out.begin(PAGE)
        write.consume(FIRST, 75_000L)
        write.consume(OUT, 20_000_000L)
        write.consume(SMALL, 1_250_000L)
        write.consume(M, 5_000_000L)
        assertEquals(OUT, write.requestBytes)
        write.transferred(3 * M - FIRST - SMALL, 13_750_000L)
        assertFalse(write.suggestsSmallRead())
        assertEquals(FIRST, out.selectedBytes)
        write.verified()
        assertEquals(OUT, out.selectedBytes)
        assertEquals(M, out.begin(PAGE).requestBytes)
    }

    @Test fun aSingleQuickPortionOrABorderlineGainCannotChangeTheFirstRead() {
        for (slow in listOf(1_400_000L, 1_800_000L, 2_400_000L)) {
            val write = LongTransferWindow(OUT, output = true).begin(PAGE)
            write.consume(FIRST, 100_000L)
            write.consume(OUT, 28_000_000L)
            write.consume(M, 28_000_000L)
            repeat(11) { write.consume(SMALL, if (it == 0 && slow > 1_400_000L) 90_000L else slow) }
            write.transferred(SMALL - FIRST, 90_000L)
            assertFalse(write.suggestsSmallRead())
            write.verified()
        }
    }

    @Test fun outsideTheOpeningIntervalOrWithInsufficientSpaceThereIsNoExtraProbe() {
        for (ns in listOf(11_999_999L, 96_000_001L)) {
            val write = LongTransferWindow(OUT, output = true).begin(PAGE)
            write.consume(FIRST, 30_000L)
            write.consume(OUT, ns)
            assertEquals(OUT, write.requestBytes)
            write.transferred(OUT - FIRST, 200_000L)
            assertFalse(write.suggestsSmallRead())
        }
        val write = LongTransferWindow(OUT, output = true).begin(6 * M)
        write.consume(FIRST, 30_000L)
        write.consume(OUT, 16_000_000L)
        assertEquals(OUT, write.requestBytes)
        write.transferred(2 * M - FIRST, 30_000L)
        assertFalse(write.suggestsSmallRead())
    }

    @Test fun aShortcutMustWinAcrossTheEntireAvailableSeriesAndFinishTheDataPhase() {
        for (wideNs in listOf(12_000_000L, 16_000_000L, 20_000_000L)) {
            for (slowTail in listOf(false, true)) {
                val out = LongTransferWindow(OUT, output = true)
                val write = out.begin(PAGE)
                write.consume(FIRST, 50_000L)
                write.consume(OUT, wideNs)
                repeat(15) {
                    write.consume(SMALL, if (slowTail && it > 0) 550_000L else 200_000L)
                    assertFalse(write.suggestsSmallRead())
                }
                write.transferred(SMALL - FIRST, 200_000L)
                assertEquals(!slowTail, write.suggestsSmallRead())
                assertEquals(FIRST, out.selectedBytes)
                write.verified()
                assertEquals(SMALL, out.selectedBytes)
                assertFalse(write.suggestsSmallRead())
            }
        }
    }

    @Test fun theTwoAndAHalfTimesThresholdIsStrictAndAnIntermediateResultChecksOneMiB() {
        for (sample in listOf(299_999L, 300_000L, 300_001L)) {
            val write = LongTransferWindow(OUT, true).begin(PAGE)
            write.consume(FIRST, 50_000L)
            write.consume(OUT, 12_000_000L)
            write.consume(SMALL, sample)
            assertEquals(if (sample < 300_000L) SMALL else M, write.requestBytes)
            assertFalse(write.suggestsSmallRead())
        }
        val short = LongTransferWindow(OUT, true).begin(PAGE - 512)
        short.consume(FIRST, 50_000L)
        short.consume(OUT, 12_000_000L)
        assertEquals(M, short.requestBytes)
    }

    @Test fun anExpensiveFurtherReductionAfterAHintCanReopenTheVerifiedReader() {
        for (ns in listOf(300_000L, 375_000L, 500_000L)) {
            val input = LongTransferWindow(IN, output = false)
            input.suggestSmallRead()
            val first = input.begin(PAGE)
            first.consume(SMALL, 14_000_000L)
            first.consume(SMALL, 14_000_000L)
            repeat(120) { first.consume(M / 16, ns) }
            assertEquals(IN, input.selectedBytes)
            first.verified()
            assertEquals(M / 16, input.selectedBytes)
            assertEquals(if (ns < 375_000L) M / 16 else IN, input.begin(PAGE).requestBytes)
        }
    }

    @Test fun aNewReadHintRequiresAnotherFreshOutputAfterARejectedShortcut() {
        val write = LongTransferWindow(OUT, true).begin(PAGE)
        write.consume(FIRST, 100_000L)
        write.consume(OUT, 15_000_000L)
        write.consume(SMALL, 900_000L)
        write.consume(M, 14_000_000L)
        repeat(10) { write.consume(SMALL, 200_000L) }
        assertFalse(write.suggestsSmallRead())
        write.transferred(SMALL - FIRST, 210_000L)
        assertTrue(write.suggestsSmallRead())
    }

    @Test fun twoAlmostEqualChargesDeferTheNextOptionalOutputProbe() {
        for (ns in listOf(14_399_999L, 14_400_000L, 17_777_777L, 17_777_778L)) {
            val out = LongTransferWindow(OUT, true)
            val write = out.begin(PAGE)
            write.consume(FIRST, 50_000L)
            write.consume(OUT, 16_000_000L)
            write.consume(SMALL, 620_000L)
            write.consume(M, ns)
            repeat(10) { write.consume(SMALL, 220_000L) }
            write.transferred(SMALL - FIRST, 210_000L)
            assertTrue(write.suggestsSmallRead())
            write.verified()
            assertEquals(SMALL, out.selectedBytes)
            val next = out.begin(PAGE)
            repeat(32) { next.consume(SMALL, 210_000L) }
            next.verified()
            val delayed = ns in 14_400_000L..17_777_777L
            assertEquals(if (delayed) SMALL else OUT, out.begin(PAGE).requestBytes)
        }
    }
}
