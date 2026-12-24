package io.github.gplaider.libusboid

import org.junit.Assert.*
import org.junit.Test

class SharedPauseTest {
    private companion object {
        const val PAGE = 8388608
        const val FULL = 2097152
        const val STEP = 524288
    }

    private fun prepared(secondPause: Boolean): LongTransferWindow {
        val input = LongTransferWindow(FULL, false)
        val opening = input.begin(PAGE)
        opening.transferred(FULL, 14_000_000L)
        repeat(12) {
            assertEquals(STEP, opening.requestBytes)
            opening.transferred(STEP, if (secondPause && it == 8) 9_000_000L else 300_000L)
        }
        opening.verified()
        assertEquals(STEP, input.selectedBytes)
        if (!secondPause) {
            val next = input.begin(PAGE)
            repeat(16) {
                assertEquals(STEP, next.requestBytes)
                next.transferred(STEP, 300_000L)
            }
            next.verified()
        }
        return input
    }

    @Test fun twoPausesAtDifferentSizesPermitAModestGain() {
        for (ns in listOf(1_081_000L, 1_159_000L, 1_175_999L)) {
            val input = prepared(true)
            val trial = input.begin(PAGE)
            repeat(4) {
                assertEquals(FULL, trial.requestBytes)
                trial.transferred(FULL, ns)
            }
            assertEquals(STEP, input.selectedBytes)
            trial.verified()
            assertEquals(FULL, input.selectedBytes)
        }
    }

    @Test fun equalityAtTheBoundaryRequiresConfirmationAfterRoundingDown() {
        for (delta in 0L..1L) {
            val input = prepared(true)
            val trial = input.begin(PAGE)
            // 1,200,000 ns times 98 / 90 rounds down to 1,306,666 ns.
            // Exactly 2% qualifies a request. Its confirmation has an
            // effective limit of 1,175,999 ns at integer precision.
            trial.transferred(FULL, 1_176_000L)
            repeat(3) {
                assertEquals(FULL, trial.requestBytes)
                trial.transferred(FULL, 1_176_000L - delta)
            }
            trial.verified()
            assertEquals(if (delta == 0L) STEP else FULL, input.selectedBytes)
        }
    }

    @Test fun noGainOrASinglePauseKeepsTheSmallerSize() {
        for ((twice, ns) in listOf(false to 1_081_000L, true to 1_176_001L, true to 1_200_000L)) {
            val input = prepared(twice)
            val trial = input.begin(PAGE)
            assertEquals(FULL, trial.requestBytes)
            trial.transferred(FULL, ns)
            repeat(12) {
                assertEquals(STEP, trial.requestBytes)
                trial.transferred(STEP, 300_000L)
            }
            trial.verified()
            assertEquals(STEP, input.selectedBytes)
        }
    }

    @Test fun oneFastSampleCannotCommitALargerSetting() {
        val input = prepared(true)
        val trial = input.begin(PAGE)
        trial.transferred(FULL, 1_150_000L)
        assertThrows(IllegalStateException::class.java) { trial.verified() }
        repeat(3) { trial.transferred(FULL, 1_280_000L) }
        trial.verified()
        assertEquals(STEP, input.selectedBytes)
    }

    @Test fun aDiscardedCommandKeepsThePreviousVerifiedSize() {
        val input = prepared(true)
        val failed = input.begin(PAGE)
        repeat(4) { failed.transferred(FULL, 1_155_000L) }
        assertEquals(STEP, input.selectedBytes)
        assertEquals(FULL, input.begin(PAGE).requestBytes)
        assertEquals(FULL, LongTransferWindow(FULL, false).selectedBytes)
    }
}
