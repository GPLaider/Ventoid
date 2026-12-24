package io.github.gplaider.libusboid.android

import java.nio.ByteBuffer
import java.util.ArrayDeque
import java.util.Random
import org.junit.Assert.*
import org.junit.Test

class ReadRequestRingTest {
    private companion object {
        const val SMALL = 262144
        const val LARGE = 2097152
    }

    @Test fun optInAndDecliningExtraHandlesLeaveTheOrdinaryLimitsIntact() {
        val ring = ReadRequestRing(LARGE)
        assertEquals(2, ring.depth)
        assertEquals(4, ring.narrowDepth)
        assertEquals(2 * (LARGE + SMALL), (0..3).sumOf { ring.buffer(it).capacity() })
        val a = ring.reserve(SMALL)
        val b = ring.reserve(LARGE)
        assertNotEquals(a, b)
        assertThrows(IllegalStateException::class.java) { ring.reserve(13) }
        assertThrows(IllegalStateException::class.java) { ring.enableSmallRequests() }
        ring.complete()
        ring.complete()
        assertEquals(4, ring.enableSmallRequests())
        for (n in listOf(SMALL, 4 * SMALL, LARGE)) {
            val plain = ReadRequestRing(n, false)
            assertEquals(plain.depth, plain.enableSmallRequests())
            repeat(plain.depth) { plain.reserve(SMALL) }
            assertThrows(IllegalStateException::class.java) { plain.reserve(SMALL) }
            assertEquals(plain.depth, plain.pending)
        }
    }

    @Test fun fourIndependentSlotsSurviveWraparoundAndUseASeparateStatusBuffer() {
        val ring = ReadRequestRing(LARGE)
        ring.enableSmallRequests()
        for (count in 1..18) {
            for (size in listOf(SMALL, LARGE, SMALL / 8, 4 * SMALL, SMALL / 2)) {
                val capacity = if (size <= SMALL) 4 else 2
                var sent = 0
                var received = 0
                var last: ByteBuffer? = null
                while (received < count) {
                    while (sent < count && ring.pending < capacity) {
                        val index = ring.reserve(size)
                        val buffer = ring.buffer(index)
                        assertTrue(buffer.isDirect)
                        assertEquals(size, buffer.remaining())
                        buffer.put(0, sent.toByte())
                        buffer.put(size - 1, sent.inv().toByte())
                        buffer.position(size)
                        sent++
                    }
                    val pending = (0 until ring.pending).map { ring.reserved(it) }
                    assertEquals(ring.pending, pending.distinct().size)
                    val result = ring.complete()
                    assertSame(ring.buffer(pending.first()), result)
                    assertEquals(size, result.remaining())
                    assertEquals(received.toByte(), result.get(0))
                    assertEquals(received.inv().toByte(), result.get(size - 1))
                    last = result
                    received++
                }
                assertEquals(0, ring.pending)
                val status = ring.buffer(ring.reserve(13))
                assertNotSame(last, status)
                status.put(ByteArray(13) { 99 })
                assertEquals((count - 1).toByte(), checkNotNull(last).get(0))
                assertEquals(13, ring.complete().remaining())
            }
        }
    }

    @Test fun reservationFailuresCannotReuseAnOutstandingRequest() {
        val ring = ReadRequestRing(LARGE)
        assertEquals(4, ring.enableSmallRequests())
        for (n in listOf(-1, 0, LARGE + 1)) {
            assertThrows(IllegalArgumentException::class.java) { ring.reserve(n) }
        }
        assertThrows(IllegalStateException::class.java) { ring.complete() }
        repeat(4) { i ->
            val index = ring.reserve(SMALL)
            assertEquals(index, ring.reserved(i))
            assertThrows(IllegalStateException::class.java) { ring.reserve(LARGE) }
        }
        assertThrows(IllegalStateException::class.java) { ring.reserve(SMALL) }
        assertEquals(4, ring.pending)
        // A declined submit and all earlier slots must still be available to cancel.
        assertEquals(setOf(0,1,2,3), (0..3).map { ring.reserved(it) }.toSet())
        assertThrows(IllegalStateException::class.java) { ring.reserved(4) }
    }

    @Test fun randomPhasesRetainSlotOwnershipAndExposeActualLengths() {
        val rng = Random(872993)
        val ring = ReadRequestRing(LARGE)
        ring.enableSmallRequests()
        repeat(4096) {
            val narrow = rng.nextBoolean()
            val depth = if (narrow) 4 else 2
            val count = 1 + rng.nextInt(48)
            val fifo = ArrayDeque<Pair<Int, Int>>()
            var sent = 0
            while (sent < count || fifo.isNotEmpty()) {
                if (fifo.isEmpty() || sent < count && fifo.size < depth && rng.nextBoolean()) {
                    val length = if (narrow) 512 * (1 + rng.nextInt(512)) else 512 * (513 + rng.nextInt(3584))
                    val actual = if (rng.nextBoolean()) length else rng.nextInt(length)
                    val slot = ring.reserve(length)
                    assertTrue(fifo.none { it.first == slot })
                    assertEquals(length, ring.buffer(slot).limit())
                    ring.buffer(slot).position(actual)
                    fifo.add(slot to actual)
                    sent++
                } else {
                    val (slot, expected) = fifo.removeFirst()
                    val value = ring.complete()
                    assertSame(ring.buffer(slot), value)
                    assertEquals(expected, value.remaining())
                }
                assertEquals(fifo.size, ring.pending)
            }
        }
    }
}
