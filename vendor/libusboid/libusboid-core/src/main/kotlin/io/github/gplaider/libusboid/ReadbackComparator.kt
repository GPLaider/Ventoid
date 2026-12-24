package io.github.gplaider.libusboid

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Exact, reusable byte comparison for a single owner. The return value is the
 * first differing byte relative to the supplied slices, or -1 for a match.
 *
 * On Android, compare native-order words in bounded chunks. Each bit is
 * preserved. Locate a mismatching byte in the original arrays, independent of
 * host endianness. HotSpot keeps its optimized byte array and buffer paths.
 */
class ReadbackComparator private constructor(
    private val packed: Boolean,
    private val accelerated: Boolean,
) {
    internal constructor(packed: Boolean) : this(packed, false)

    // Each instance captures its implementation once, before comparing bytes.
    constructor() : this(System.getProperty("java.vm.name") == "Dalvik", nativeComparisonEnabled)

    private val left = LongArray(if (packed) 8192 else 0)
    private val right = LongArray(left.size)

    fun mismatch(
        expected: ByteArray, expectedOffset: Int,
        actual: ByteArray, actualOffset: Int,
        length: Int,
    ): Int {
        require(length >= 0 && expectedOffset >= 0 && expectedOffset <= expected.size - length)
        require(actualOffset >= 0 && actualOffset <= actual.size - length)
        if (length == 0 || (expected === actual && expectedOffset == actualOffset)) return -1
        if (accelerated && length in MIN_NATIVE..MAX_NATIVE) {
            return NativeReadback.compare(expected, expectedOffset, actual, actualOffset, length)
        }
        if (!packed) {
            val same = if (expected.size == length && actual.size == length) {
                expected.contentEquals(actual)
            } else {
                ByteBuffer.wrap(expected, expectedOffset, length) == ByteBuffer.wrap(actual, actualOffset, length)
            }
            if (same) return -1
        }

        val checked = if (packed && length >= 4096) {
            matchedPrefix(expected, expectedOffset, ByteBuffer.wrap(actual, actualOffset, length))
        } else 0
        return firstDifference(expected, expectedOffset, actual, actualOffset, checked, length)
    }

    /**
     * Compare the exact remaining slice. The result is relative to the
     * buffer's current position. Neither position, limit nor byte order
     * changes. Keep both inputs stable for the duration of the call.
     */
    fun mismatch(expected: ByteArray, expectedOffset: Int, data: ByteBuffer): Int {
        val length = data.remaining()
        require(expectedOffset >= 0 && expectedOffset <= expected.size - length)
        if (accelerated && length in MIN_NATIVE..MAX_NATIVE && data.isDirect) {
            return NativeReadback.compareDirect(expected, expectedOffset, data)
        }
        if (data.hasArray()) {
            return mismatch(expected, expectedOffset, data.array(), data.arrayOffset() + data.position(), length)
        }
        if (!packed && ByteBuffer.wrap(expected, expectedOffset, length) == data) return -1
        // Read native words straight from the completed request. The private
        // duplicate owns the byte order and never outlives this comparison.
        val checked = if (packed && length >= 4096) {
            matchedPrefix(expected, expectedOffset, data.duplicate())
        } else 0
        val base = data.position()
        for (index in checked until length) {
            if (expected[expectedOffset + index] != data.get(base + index)) return index
        }
        return -1
    }

    /** Return a byte index at the first unequal word or at the unexamined tail. */
    private fun matchedPrefix(expected: ByteArray, offset: Int, data: ByteBuffer): Int {
        val order = ByteOrder.nativeOrder()
        val a = ByteBuffer.wrap(expected, offset, data.remaining()).order(order).asLongBuffer()
        val b = data.order(order).asLongBuffer()
        var checked = 0
        while (a.hasRemaining()) {
            val count = minOf(a.remaining(), left.size)
            a.get(left, 0, count)
            b.get(right, 0, count)
            // Only inspect valid words in the last, possibly short chunk.
            if (count != left.size || !left.contentEquals(right)) {
                for (word in 0 until count) {
                    if (left[word] != right[word]) return checked + word * 8
                }
            }
            checked += count * 8
        }
        return checked
    }

    private fun firstDifference(
        expected: ByteArray, expectedOffset: Int,
        actual: ByteArray, actualOffset: Int,
        start: Int, end: Int,
    ): Int {
        for (index in start until end) {
            if (expected[expectedOffset + index] != actual[actualOffset + index]) return index
        }
        return -1
    }

    companion object {
        private const val MIN_NATIVE = 65536
        private const val MAX_NATIVE = 8388608

        /** A Kotlin-only instance even in an application that opted into native comparison. */
        fun portable(): ReadbackComparator =
            ReadbackComparator(System.getProperty("java.vm.name") == "Dalvik", false)

        @Volatile
        var nativeComparisonEnabled = false
            private set

        /**
         * Optional application opt-in before opening any device. The library
         * ships no native binaries. A missing module keeps the Kotlin path.
         * A loaded module must pass a known-answer test before it is usable.
         */
        @Synchronized
        fun enableNativeComparison(): Boolean {
            if (nativeComparisonEnabled) return true
            if (System.getProperty("java.vm.name") != "Dalvik") return false
            try {
                System.loadLibrary("rufid_readback_v1")
            } catch (_: UnsatisfiedLinkError) {
                return false
            }
            NativeReadback.checkImplementation()
            nativeComparisonEnabled = true
            return true
        }
    }
}
