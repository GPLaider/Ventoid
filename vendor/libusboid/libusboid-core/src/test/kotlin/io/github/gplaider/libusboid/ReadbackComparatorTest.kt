package io.github.gplaider.libusboid

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Random
import org.junit.Assert.*
import org.junit.Test

class ReadbackComparatorTest {
    @Test fun checksBothBackendsForEveryTailAndAlignment() {
        val random = Random(68)
        val data = ByteArray(2 * 65536 + 64).also(random::nextBytes)
        val other = ByteArray(data.size)
        for (packed in listOf(true, false)) {
            val comparator = ReadbackComparator(packed)
            for (base in listOf(0, 512, 4095, 4096, 65535, 65536, 131072)) for (tail in 0..7) {
                val n = base + tail
                val a = tail + 1
                val b = 9 - tail
                other.fill(0x4a)
                data.copyInto(other, b, a, a+n)
                fun mismatch() = comparator.mismatch(data, a, other, b, n)
                assertEquals(-1, mismatch())
                for (i in listOf(0, 7, 8, 4095, 65535, 65536, n-1).filter { it in 0 until n }) {
                    other[b+i] = (other[b+i].toInt() xor 128).toByte()
                    assertEquals(i, mismatch())
                    other[b+i] = data[a+i]
                }
                assertEquals(-1, mismatch())
            }
        }
    }

    @Test fun staleWordsAndMultipleDifferencesCannotHideTheFirstByte() {
        for (packed in listOf(true,false)) {
            val comparator = ReadbackComparator(packed)
            val left = ByteArray(2097152)
            val right = left.copyOf()
            right[65535] = -1
            right[right.lastIndex] = 1
            assertEquals(65535, comparator.mismatch(left,0,right,0,left.size))
            assertEquals(-1, comparator.mismatch(left,0,right,0,5001))
            right[65535] = 0
            assertEquals(right.lastIndex, comparator.mismatch(left,0,right,0,left.size))
            right[right.lastIndex] = 0
            assertEquals(-1, comparator.mismatch(left,0,right,0,left.size))
        }
    }

    @Test fun validatesBothRangesIncludingAliasesAndOverflow() {
        val bytes = ByteArray(64)
        val c = ReadbackComparator(true)
        assertEquals(-1, c.mismatch(bytes,64,bytes,64,0))
        for (i in listOf(-1,65,Int.MAX_VALUE)) {
            assertThrows(IllegalArgumentException::class.java) { c.mismatch(bytes,i,bytes,0,0) }
            assertThrows(IllegalArgumentException::class.java) { c.mismatch(bytes,0,bytes,i,0) }
            assertThrows(IllegalArgumentException::class.java) { c.mismatch(bytes,0,bytes,0,i) }
        }
        val data = ByteArray(200000)
        data[70001] = 1
        assertEquals(70000, c.mismatch(data,0,data,1,110000))
    }

    @Test fun directReadOnlyAndSlicedBuffersKeepTheirLimitsOrderAndOffsets() {
        val data = ByteArray(1048576 + 64).also(Random(256)::nextBytes)
        for (direct in listOf(true, false)) {
            val raw = if (direct) ByteBuffer.allocateDirect(data.size) else ByteBuffer.allocate(data.size)
            for (packed in listOf(true, false)) {
                val compare = ReadbackComparator(packed)
                for (n in listOf(0, 1, 7, 9, 4095, 4096, 4097, 65535, 65536, 65543, 1048576)) {
                    for (pad in listOf(0, 1, 3, 7)) {
                        raw.clear()
                        raw.position(3 + pad)
                        raw.put(data, 9, n)
                        raw.position(3)
                        raw.limit(3 + pad + n)
                        val part = raw.slice()
                        part.position(pad)
                        for (view in listOf(part, part.asReadOnlyBuffer())) {
                            view.order(ByteOrder.BIG_ENDIAN)
                            fun mismatch() = compare.mismatch(data, 9, view)
                            assertEquals(-1, mismatch())
                            for (i in listOf(0, 3, 7, 8, 4095, 65535, 65536, n - 1).filter { it in 0 until n }) {
                                part.put(pad+i, (data[9+i].toInt() xor 128).toByte())
                                assertEquals(i, mismatch())
                                part.put(pad+i, data[9+i])
                            }
                            assertEquals(-1, mismatch())
                            assertEquals(pad, view.position())
                            assertEquals(n + pad, view.limit())
                            assertEquals(ByteOrder.BIG_ENDIAN, view.order())
                            assertThrows(IllegalArgumentException::class.java) {
                                compare.mismatch(data, Int.MAX_VALUE, view)
                            }
                        }
                    }
                }
            }
        }
    }
}
