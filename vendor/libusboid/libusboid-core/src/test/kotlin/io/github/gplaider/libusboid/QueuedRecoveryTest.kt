package io.github.gplaider.libusboid

import org.junit.Assert.*
import org.junit.Test

class QueuedRecoveryTest {
    private companion object {
        const val M = 1048576
        const val PAGE = 8 * M
        const val SMALL = M / 16
        const val MID = M / 8
    }

    private fun prepared(cost: Long = 82_449L): LongTransferWindow {
        val input = LongTransferWindow(2 * M, false)
        repeat(12) {
            val trial = input.begin(PAGE)
            var left = PAGE
            while (left > 0) {
                val n = minOf(trial.requestBytes, left)
                trial.transferred(n, if (n > SMALL) 18_121_141L else cost)
                left -= n
            }
            trial.verified()
        }
        assertEquals(SMALL, input.selectedBytes)
        return input
    }

    private fun retry(input: LongTransferWindow, initial: Long, later: Long): Int {
        val trial = input.begin(PAGE)
        assertEquals(MID, trial.requestBytes)
        trial.transferred(MID, initial)
        val second = trial.requestBytes
        var left = PAGE - MID
        while (left > 0) {
            val n = minOf(trial.requestBytes, left)
            trial.transferred(n, if (n > MID) 18_121_141L else if (n == MID) later else 82_449L)
            left -= n
        }
        assertEquals(SMALL, input.selectedBytes)
        trial.verified()
        return second
    }

    @Test fun anIsolatedSampleFollowedByCheapReadsQualifies() {
        val input = prepared()
        assertEquals(MID, retry(input, 150_142L, 82_449L))
        assertEquals(MID, input.selectedBytes)
    }

    @Test fun confirmationStillNeedsTenPercentOnTwoSmallReads() {
        for (cost in listOf(148_408L, 148_409L)) {
            val input = prepared()
            assertEquals(MID, retry(input, 150_142L, cost))
            assertEquals(if (cost == 148_408L) MID else SMALL, input.selectedBytes)
        }
    }

    @Test fun theIsolatedSampleCannotExceedItsBudget() {
        val input = prepared()
        assertEquals(SMALL, retry(input, 197_878L, 10_000L))
        assertEquals(SMALL, input.selectedBytes)
        val second = prepared()
        assertEquals(MID, retry(second, 197_877L, 100_000L))
        assertEquals(MID, second.selectedBytes)
    }

    @Test fun incompleteCommandNeverPublishesTheProposal() {
        val input = prepared()
        val trial = input.begin(PAGE)
        trial.transferred(MID, 150_142L)
        trial.transferred(MID, 82_449L)
        assertThrows(IllegalStateException::class.java) { trial.verified() }
        assertEquals(SMALL, input.selectedBytes)
    }

    @Test fun aSeverePauseDiscardsTheMiddleTrial() {
        val input = prepared()
        val trial = input.begin(PAGE)
        trial.transferred(MID, 200_000_000L)
        assertEquals(16384, trial.requestBytes)
        assertEquals(SMALL, input.selectedBytes)
    }
}
