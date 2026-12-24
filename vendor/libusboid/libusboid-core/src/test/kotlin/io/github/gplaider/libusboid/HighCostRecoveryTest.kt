package io.github.gplaider.libusboid

import org.junit.Assert.*
import org.junit.Test

class HighCostRecoveryTest {
    private companion object {
        const val M = 1048576
        const val LIMIT = 2 * M
        const val STEP = M / 2
        const val PAGE = 8 * M
    }

    private fun LongTransferWindow.Trial.accept(bytes: Int, ns: Long) {
        assertEquals(bytes, requestBytes)
        transferred(bytes, ns)
    }

    @Test fun wakeUpDelayDoesNotGetBilledAgainAtTheNextBoundary() {
        for (recovered in listOf(true, false)) {
            val direction = LongTransferWindow(LIMIT, false)
            val opening = direction.begin(PAGE)
            opening.accept(LIMIT, 14_000_000L)
            repeat(12) {
                opening.accept(STEP, 300_000L)
                assertEquals(LIMIT, direction.selectedBytes)
            }
            opening.verified()
            assertEquals(STEP, direction.selectedBytes)
            val waiting = direction.begin(PAGE)
            repeat(16) { waiting.accept(STEP, if (it == 0) 13_000_000L else 300_000L) }
            assertEquals(STEP, direction.selectedBytes)
            waiting.verified()
            val second = direction.begin(PAGE)
            second.accept(LIMIT, if (recovered) 810_000L else 14_000_000L)
            if (recovered) repeat(3) { second.accept(LIMIT, 810_000L) }
            else repeat(12) { second.accept(STEP, 300_000L) }
            assertEquals(STEP, direction.selectedBytes)
            second.verified()
            val expected = if (recovered) LIMIT else STEP
            assertEquals(expected, direction.selectedBytes)
            assertEquals(expected, direction.begin(PAGE).requestBytes)
        }
    }

    @Test fun aFailedTrialCannotChangeTheLastVerifiedLimit() {
        val direction = LongTransferWindow(LIMIT, false)
        val trial = direction.begin(PAGE)
        trial.accept(LIMIT, 14_000_000L)
        repeat(12) { trial.accept(STEP, 300_000L) }
        trial.verified()
        val waiting = direction.begin(PAGE)
        repeat(16) { waiting.accept(STEP, 300_000L) }
        waiting.verified()
        val next = direction.begin(PAGE)
        next.accept(LIMIT, 810_000L)
        assertThrows(IllegalStateException::class.java) { next.verified() }
        assertEquals(STEP, direction.selectedBytes)
    }

    @Test fun aDeeperReductionMustWaitForMoreThanOneCommand() {
        val direction = LongTransferWindow(LIMIT, false)
        val trial = direction.begin(PAGE)
        trial.accept(LIMIT, 14_000_000L)
        trial.accept(STEP, 14_000_000L)
        repeat(22) { trial.accept(M / 4, 260_000L) }
        trial.verified()
        assertEquals(M / 4, direction.selectedBytes)
        repeat(2) {
            val more = direction.begin(PAGE)
            repeat(32) { more.accept(M / 4, 260_000L) }
            more.verified()
        }
        assertEquals(LIMIT, direction.begin(PAGE).requestBytes)
    }

    @Test fun aPartialPageCannotAdvanceTheReopeningWithoutACompletedCheck() {
        val input = LongTransferWindow(LIMIT, false)
        val first = input.begin(PAGE)
        first.accept(LIMIT, 14_000_000L)
        repeat(12) { first.accept(STEP, 300_000L) }
        first.verified()
        val partial = input.begin(PAGE)
        repeat(15) { partial.accept(STEP, 300_000L) }
        assertThrows(IllegalStateException::class.java) { partial.verified() }
        assertEquals(STEP, input.begin(PAGE).requestBytes)
    }

    @Test fun outputRetestIsDelayedAfterDirectOrExpensiveSteps() {
        for (delay in listOf(15_000_000L, 20_000_000L, 20_000_001L, 23_999_999L,
            24_000_000L, 32_000_000L, 96_000_000L)) {
            val direct = delay <= 20_000_000L
            val output = LongTransferWindow(4 * M, true)
            val opening = output.begin(PAGE)
            opening.accept(16384, 55_000L)
            opening.accept(4 * M, delay)
            if (!direct) opening.accept(M, delay)
            repeat(if (direct) 15 else 11) { opening.accept(M / 4, 230_000L) }
            opening.transferred(M / 4 - 16384, 225_000L)
            assertTrue(opening.suggestsSmallRead())
            opening.verified()
            repeat(if (direct || delay >= 24_000_000L) 2 else 1) {
                val waiting = output.begin(PAGE)
                repeat(32) { waiting.accept(M / 4, 230_000L) }
                assertFalse(waiting.suggestsSmallRead())
                waiting.verified()
            }
            val retry = output.begin(PAGE)
            repeat(2) { retry.accept(4 * M, 920_000L) }
            assertEquals(M / 4, output.selectedBytes)
            retry.verified()
            assertEquals(4 * M, output.selectedBytes)
        }
    }

    @Test fun expensiveInitialStepDownToOneMiBDoesNotInferAReadLimit() {
        for (delay in listOf(23_999_999L, 24_000_000L)) {
            val output = LongTransferWindow(4 * M, true)
            val write = output.begin(PAGE)
            write.accept(16384, 55_000L)
            write.accept(4 * M, delay)
            repeat(3) { write.accept(M, 730_000L) }
            write.transferred(M - 16384, 690_000L)
            assertFalse(write.suggestsSmallRead())
            write.verified()
            repeat(if (delay >= 24_000_000L) 2 else 1) {
                val waiting = output.begin(PAGE)
                repeat(8) { waiting.accept(M, 710_000L) }
                waiting.verified()
            }
            assertEquals(4 * M, output.begin(PAGE).requestBytes)
            assertEquals(M, output.selectedBytes)
        }
    }
}
