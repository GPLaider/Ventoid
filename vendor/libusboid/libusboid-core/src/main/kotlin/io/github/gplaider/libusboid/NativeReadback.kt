package io.github.gplaider.libusboid

import java.io.IOException
import java.nio.ByteBuffer

/** Optional, exact slice comparison. This module has no access to the USB connection. */
internal object NativeReadback {
    private external fun arrays(a: ByteArray, x: Int, b: ByteArray, y: Int, length: Int): Int
    private external fun direct(a: ByteArray, x: Int, b: ByteBuffer, y: Int, length: Int): Int

    private fun checked(result: Int, length: Int): Int {
        if (result !in -1 until length) throw IOException("Invalid native comparison result")
        return result
    }

    fun compare(a: ByteArray, x: Int, b: ByteArray, y: Int, length: Int): Int =
        checked(arrays(a, x, b, y, length), length)

    fun compareDirect(a: ByteArray, x: Int, b: ByteBuffer): Int =
        checked(direct(a, x, b, b.position(), b.remaining()), b.remaining())

    fun checkImplementation() {
        for (length in intArrayOf(65536, 131075)) {
            val a = ByteArray(length + 3) { (it * 131 + it / 419).toByte() }
            val b = ByteArray(length + 9)
            a.copyInto(b, 7, 3, 3 + length)
            val buffer = ByteBuffer.allocateDirect(b.size)
            buffer.put(b)
            buffer.limit(7 + length)
            buffer.position(7)
            fun checkPosition(wanted: Int) {
                check(compare(a, 3, b, 7, length) == wanted)
                check(compareDirect(a, 3, buffer) == wanted)
            }
            checkPosition(-1)
            for (at in intArrayOf(0, 4096, length - 1)) {
                b[7 + at] = (a[3 + at].toInt() xor 128).toByte()
                buffer.put(7 + at, b[7 + at])
                checkPosition(at)
                b[7 + at] = a[3 + at]
                buffer.put(7 + at, b[7 + at])
            }
            checkPosition(-1)
            val faults = intArrayOf(length / 4, length / 2, length - 2)
            for (at in faults) {
                b[7 + at] = (a[3 + at].toInt() xor 128).toByte()
                buffer.put(7 + at, b[7 + at])
            }
            checkPosition(faults[0])
            for (at in faults) {
                b[7 + at] = a[3 + at]
                buffer.put(7 + at, b[7 + at])
            }
            checkPosition(-1)
        }
    }
}
