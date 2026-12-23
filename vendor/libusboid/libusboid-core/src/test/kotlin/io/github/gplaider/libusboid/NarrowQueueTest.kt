package io.github.gplaider.libusboid

import java.io.IOException
import java.nio.ByteBuffer
import java.util.ArrayDeque
import org.junit.Assert.*
import org.junit.Test

class NarrowQueueTest {
    private companion object {
        const val M = 1048576
        const val SMALL = M/4
        const val PAGE = 8*M
        val bytes = ByteArray(PAGE) { (it xor (it ushr 13) xor (it ushr 19)).toByte() }
    }

    private class Queue(
        val extra: Int = 4,
        val shorter: Int = -1,
        val flipped: Int = -1,
        val stall: Boolean = false,
    ) : BulkReadQueue, ReadClock {
        override val depth = 2
        private val pending = ArrayDeque<ByteBuffer>()
        private var clock = 0L
        var peak = 0
        var peakBytes = 0
        var enabled = false
        var observedWide = false
        var observedSmall = false
        var sent = 0
        var status = 0
        var closed = false
        var total = PAGE
        var received = 0
        override fun nanos(): Long = clock
        override fun enableSmallRequests(): Int {
            check(!enabled && !closed && sent == 0)
            enabled = true
            return extra
        }
        override fun enqueue(length: Int) {
            check(!closed && enabled)
            if (length == 13) {
                check(sent == total && pending.isEmpty())
                pending.add(ByteBuffer.wrap(ByteArray(13) { 37 }))
                status++
                return
            }
            check(length > 0 && length <= 2*M && sent + length <= total && sent%PAGE + length <= PAGE)
            if (length > SMALL) {
                observedWide = true
                check(pending.size < depth && pending.none { it.remaining() <= SMALL })
            } else {
                observedSmall = true
            }
            check(pending.size < extra)
            val view = if (flipped in sent until sent+length) {
                val copy = bytes.copyOfRange(sent%PAGE, sent%PAGE+length)
                copy[flipped-sent] = (copy[flipped-sent].toInt() xor 1).toByte()
                ByteBuffer.wrap(copy)
            } else ByteBuffer.wrap(bytes,sent%PAGE,length).slice()
            pending.add(view)
            peak = maxOf(peak,pending.size)
            peakBytes=maxOf(peakBytes,pending.sumOf { it.remaining() })
            sent += length
        }
        override fun receive(timeoutMs: Int): ByteBuffer {
            check(!closed && pending.isNotEmpty() && timeoutMs > 0)
            val value=pending.removeFirst()
            if (stall && value.remaining()>SMALL && sent in 8*M..56*M) clock+=16_000_000L
            else clock+=if (value.remaining()<=SMALL) 180_000L else 440_000L
            if (received++ == shorter) value.limit(value.limit()-1)
            return value
        }
        override fun close() {
            check(!closed)
            closed=true
            pending.clear()
        }
    }

    private fun run(q: Queue, length:Int=PAGE, hinted:Boolean=true):Int {
        val reader=QueuedReadback(q,2*M,true,q)
        reader.use {
            q.total=length
            reader.enableLongWindow()
            if (hinted) reader.suggestSmallRead()
            val status=ByteArray(13)
            var pages=1
            val extra: (() -> ReadbackPage)? = if(length==PAGE)null else ({
                pages++
                ReadbackPage(bytes,0)
            })
            val bad=reader.compare(ReadbackComparator(),bytes,0,length,5000,status,extra)
            assertTrue(status.all { it == 37.toByte() })
            assertEquals(1,q.status)
            assertEquals(length,q.sent)
            assertEquals(2*M,reader.selectedBytes)
            if (bad<0) {
                reader.verified(3_000_000L)
                assertEquals(length/PAGE,pages)
            } else {
                assertThrows(IllegalStateException::class.java) { reader.verified(3_000_000L) }
                assertEquals(2*M,reader.selectedBytes)
            }
            return bad
        }
    }

    @Test fun onlyAnOptedInNarrowStreamCanUseTheExtraSlots() {
        for (depth in listOf(2,4)) {
            val q=Queue(depth)
            assertEquals(-1,run(q))
            assertEquals(depth,q.peak)
            assertEquals(depth*SMALL,q.peakBytes)
            assertTrue(q.closed)
        }
        val wide=Queue()
        assertEquals(-1,run(wide,hinted=false))
        assertEquals(2,wide.peak)
        assertEquals(4*M,wide.peakBytes)
    }
    @Test fun invalidDepthStopsBeforeFirstTransfer() {
        for (value in listOf(-1,0,1,3,5,8,9,Int.MAX_VALUE)) {
            val q=Queue(value)
            assertThrows(IllegalArgumentException::class.java) { run(q) }
            assertTrue(q.closed)
            assertEquals(0,q.sent)
        }
    }
    @Test fun everyShortDataOrStatusCompletionFailsTheCommand() {
        for (shorter in 0..32) {
            val q=Queue(shorter=shorter)
            assertThrows(IOException::class.java) { run(q) }
            assertEquals(shorter+1,q.received)
            assertTrue(q.closed)
        }
    }
    @Test fun firstDifferenceIsExactAcrossTheEntireFinalComparison() {
        for (pos in listOf(0,1,SMALL-1,SMALL,SMALL+1,4*SMALL,2*M-1,PAGE-1,PAGE,
            PAGE+1,2*PAGE-1,2*PAGE,3*PAGE-1)) {
            val q=Queue(flipped=pos)
            assertEquals(pos,run(q,3*PAGE))
            assertTrue(q.closed)
        }
    }
    @Test fun aChangeOfRateCanDrainAndReopenTheLargerSlots() {
        val q=Queue(stall=true)
        var recovered=false
        QueuedReadback(q,2*M,true,q).use { reader ->
            reader.enableLongWindow()
            repeat(56) {
                q.total=q.sent+PAGE
                val status=ByteArray(13)
                val answer=reader.compare(ReadbackComparator(),bytes,0,PAGE,5000,status)
                assertEquals(-1,answer)
                reader.verified(4_000_000L)
                if (it>7 && reader.selectedBytes==2*M) recovered=true
                assertTrue(q.peakBytes<=4*M)
            }
        }
        assertEquals(56,q.status)
        assertTrue(q.observedSmall && q.observedWide && recovered && q.closed)
        assertEquals(4,q.peak)
    }
}
