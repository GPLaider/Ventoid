package io.github.gplaider.libusboid

import java.nio.ByteBuffer
import java.util.ArrayDeque
import org.junit.Assert.*
import org.junit.Test

class WideRecoveryTest {
    private companion object {
        const val K = 1024
        const val M = K * K
        const val CEILING = 2 * M
        const val PAGE = 8 * M
    }

    private fun delay(bytes: Int) = if (bytes > 256 * K) 14_000_000L else 380_000L

    @Test fun aPlateauReachesTheLastFastTierOnlyAfterAFullSample() {
        val group = LongTransferWindow(CEILING, output = false)
        val trial = group.begin(PAGE)
        for (size in listOf(CEILING, 512 * K) + List(22) { 256 * K }) {
            assertEquals(size, trial.requestBytes)
            trial.transferred(size, delay(size))
            assertEquals(CEILING, group.selectedBytes)
        }
        trial.verified()
        assertEquals(256 * K, group.selectedBytes)
        assertEquals(256 * K, group.begin(PAGE).requestBytes)
    }

    @Test fun cheapFirstTransferDoesNotHideTheRestOfTheEqualByteSample() {
        val group = LongTransferWindow(CEILING, output = false)
        val trial = group.begin(4 * M)
        trial.transferred(CEILING, 12_000_000L)
        repeat(4) {
            assertEquals(M / 2, trial.requestBytes)
            trial.transferred(M / 2, if (it == 0) 100_000L else 4_000_000L)
        }
        trial.verified()
        assertEquals(CEILING, group.selectedBytes)
    }

    @Test fun expensiveLateReductionNeedsEightObservedTransfersAndAVerifiedCommand() {
        val prefix = listOf(CEILING, 512 * K, 256 * K, 64 * K, 32 * K)
        for (n in listOf(7, 8)) for (expensive in listOf(true, false)) {
            val group = LongTransferWindow(CEILING, output = false)
            val trial = group.begin(prefix.sum() + CEILING + n * 16 * K)
            for (size in prefix) {
                assertEquals(size, trial.requestBytes)
                trial.transferred(size, 14_000_000L)
            }
            repeat(128 + n) {
                assertEquals(16 * K, trial.requestBytes)
                trial.transferred(16 * K, if (it < 128 || !expensive) 50_000L else 200_000L)
            }
            assertEquals(CEILING, group.selectedBytes)
            trial.verified()
            assertEquals(16 * K, group.selectedBytes)
            val expected = if (n >= 8 && expensive) CEILING else 16 * K
            assertEquals(expected, group.begin(PAGE).requestBytes)
        }
    }

    @Test fun anUnfinishedSmallerSampleDoesNotChangeTheNextCommand() {
        val group = LongTransferWindow(CEILING, output = false)
        val trial = group.begin(4 * M)
        trial.transferred(CEILING, 8_000_000L)
        trial.transferred(512 * K, 8_000_000L)
        repeat(6) { trial.transferred(256 * K, 90_000L) }
        trial.verified()
        assertEquals(CEILING, group.selectedBytes)
        assertEquals(CEILING, group.begin(PAGE).requestBytes)
    }

    @Test fun aConservativeStartAndShortReadNeverTrainTheOpeningTrial() {
        val group = LongTransferWindow(CEILING, output = false)
        val short = group.begin(CEILING)
        short.transferred(CEILING, 25_000_000L)
        short.verified()
        assertEquals(CEILING, group.begin(PAGE).requestBytes)
        val hung = LongTransferWindow(CEILING, output = false).begin(PAGE)
        hung.transferred(CEILING, 800_000_000L)
        assertEquals(16 * K, hung.requestBytes)
        val write = LongTransferWindow(4 * M, output = true).begin(PAGE)
        assertEquals(16 * K, write.requestBytes)
    }

    private class Source(val delayedReceive: Boolean, val bad: Int) : BulkReadQueue, ReadClock {
        override val depth = 2
        val data = ByteArray(PAGE + 48) { (it * 79 + it / 509).toByte() }
        val requests = mutableListOf<Int>()
        private val pending = ArrayDeque<Pair<ByteBuffer, Long>>()
        private var time = 0L
        var sent = 0
        var statuses = 0
        override fun nanos() = time
        override fun enqueue(length: Int) {
            check(pending.size < depth)
            if (length == 13) {
                check(pending.isEmpty() && sent == PAGE)
                statuses++
                pending.add(ByteBuffer.allocate(13) to 0L)
                return
            }
            requests += length
            val bytes = ByteBuffer.allocate(length + 7)
            bytes.position(7)
            bytes.put(data, 17 + sent, length)
            if (bad in sent until sent + length) {
                val at = 7 + bad - sent
                bytes.put(at, (bytes.get(at).toInt() xor 1).toByte())
            }
            bytes.position(7)
            val delay = if (length > 256 * K) 14_000_000L else 380_000L
            if (!delayedReceive) time += delay
            pending.add(bytes.asReadOnlyBuffer() to if (delayedReceive) delay else 0L)
            sent += length
        }
        override fun receive(timeoutMs: Int): ByteBuffer {
            val (bytes, ns) = pending.removeFirst()
            time += ns
            return bytes
        }
        override fun close() { check(pending.isEmpty()) }
    }

    @Test fun resizedReadsCheckEveryByteDrainStatusAndDiscardFailedTrials() {
        for (late in listOf(false, true)) for (bad in listOf(-1, 0, CEILING - 1, CEILING,
            CEILING + M / 2, 7 * M + 9, PAGE - 1)) {
            val stream = Source(late, bad)
            QueuedReadback(stream, CEILING, true, stream).use { path ->
                path.enableLongWindow()
                val found = path.compare(ReadbackComparator(true), stream.data, 17, PAGE, 5000, ByteArray(13))
                assertEquals(bad, found)
                assertEquals(1, stream.statuses)
                assertEquals(PAGE, stream.sent)
                assertEquals(listOf(CEILING, M / 2) + List(22) { M / 4 }, stream.requests)
                assertEquals(CEILING, path.selectedBytes)
                if (bad == -1) {
                    path.verified(35_000_000L)
                    assertEquals(M / 4, path.selectedBytes)
                }
            }
        }
    }
}
