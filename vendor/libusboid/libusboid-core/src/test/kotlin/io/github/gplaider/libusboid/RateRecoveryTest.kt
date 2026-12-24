package io.github.gplaider.libusboid

import org.junit.Assert.*
import org.junit.Test

class RateRecoveryTest {
    private companion object {
        const val M = 1048576
        const val PAGE = 8 * M
        const val LARGE = 2 * M
        const val STEP = M / 2
        const val FAST = 770_000L
        const val SLOW = 14_000_000L
    }

    private fun LongTransferWindow.Trial.accept(bytes: Int, time: Long) {
        assertEquals(bytes, requestBytes)
        transferred(bytes, time)
    }

    private fun initial(pause: Long): LongTransferWindow {
        val input = LongTransferWindow(LARGE, false)
        val first = input.begin(PAGE)
        first.accept(LARGE, SLOW)
        repeat(12) { first.accept(STEP, if (it == 8) pause else 300_000L) }
        assertEquals(LARGE, input.selectedBytes)
        first.verified()
        assertEquals(STEP, input.selectedBytes)
        return input
    }

    private fun recovered(pause: Long = 9_000_000L): LongTransferWindow {
        val input = initial(pause)
        val trial = input.begin(PAGE)
        repeat(4) { trial.accept(LARGE, FAST) }
        assertEquals(STEP, input.selectedBytes)
        trial.verified()
        assertEquals(LARGE, input.selectedBytes)
        return input
    }

    @Test fun aSingleExpensiveSmallPortionCanReopenTheLimitAfterVerification() {
        for (pause in listOf(300_000L, 2_799_999L, 2_800_000L, 9_000_000L)) {
            val input = initial(pause)
            assertEquals(if (pause >= 2_800_000L) LARGE else STEP, input.begin(PAGE).requestBytes)
        }
    }

    @Test fun aRejectedLargeTrialDoesNotStartTheLargeRequestPreference() {
        val input = initial(9_000_000L)
        val trial = input.begin(PAGE)
        trial.accept(LARGE, SLOW)
        repeat(12) { trial.accept(STEP, 300_000L) }
        trial.verified()
        assertEquals(STEP, input.selectedBytes)
        assertEquals(STEP, input.begin(PAGE).requestBytes)
    }

    @Test fun sustainedCostsEndThePreferenceEvenAcrossACommandBoundary() {
        for (pause in listOf(4_000_000L, 5_599_999L, 5_600_000L, 9_000_000L)) {
            val input = recovered(pause)
            val count = if (pause >= 5_600_000L) 3 else 4
            val first = input.begin(PAGE)
            repeat(2) { first.accept(LARGE, FAST) }
            repeat(2) { first.accept(LARGE, SLOW) }
            first.verified()
            val more = input.begin(PAGE)
            repeat(count - 2) { more.accept(LARGE, SLOW) }
            assertEquals(STEP, more.requestBytes)
            // Merely observing the slower portion cannot commit the trial.
            assertEquals(LARGE, input.selectedBytes)
            assertThrows(IllegalStateException::class.java) { more.verified() }
        }
    }

    @Test fun changingRatesAndBriefPausesDoNotCauseRepeatedSizeChanges() {
        val input = recovered(4_000_000L)
        repeat(9) {
            val trial = input.begin(PAGE)
            for (ns in listOf(FAST, 16_000_000L, 16_000_000L, 8_000_000L)) trial.accept(LARGE, ns)
            trial.verified()
            assertEquals(LARGE, input.selectedBytes)
        }
    }

    @Test fun longDelaysAlwaysLeaveThePreference() {
        val input = recovered()
        val trial = input.begin(PAGE)
        trial.accept(LARGE, 48_000_000L)
        assertEquals(STEP, trial.requestBytes)
        val second = recovered().begin(PAGE)
        second.accept(LARGE, 900_000_000L)
        assertEquals(16384, second.requestBytes)
    }

    @Test fun recoveryIsLocalToOneDirectionAndOneConnection() {
        val fast = recovered()
        val fresh = LongTransferWindow(LARGE, false)
        val other = LongTransferWindow(4 * M, true)
        val current = fast.begin(PAGE)
        current.accept(LARGE, SLOW)
        assertEquals(LARGE, current.requestBytes)
        val start = fresh.begin(PAGE)
        start.accept(LARGE, SLOW)
        assertEquals(STEP, start.requestBytes)
        assertEquals(16384, other.begin(PAGE).requestBytes)
    }
}
