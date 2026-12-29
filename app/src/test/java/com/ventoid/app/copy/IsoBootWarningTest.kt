package com.ventoid.app.copy

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CancellationException

class IsoBootWarningTest {
    private val isoSize = 6_256_640L
    private val standard = "7ae9da32c9bf42bc9eb6fe53c5137e3619d9e2618d42a11f601ea4af25c7e555"
    private val grub = "8a8e257b37cf5983c913006a268ede5b0ed144fe356e7bf807398c7b2bea8390"

    @Test
    fun `only the unpacked standard x86-64 image matches the boot warning`() {
        val warning = IsoBootWarning.MEMTEST_9_20_X86_64_LEGACY_BIOS
        assertEquals(warning, IsoBootWarning.identify(isoSize, standard))
        assertEquals(warning, IsoBootWarning.identify(isoSize, standard.uppercase()))
        assertNull(IsoBootWarning.identify(20_295_680L, grub))
        assertNull(IsoBootWarning.identify(isoSize, grub))
        // Memtest86+ 9.00 x86-64 uses the same file name and byte count.
        val earlier = "b9aacd5a9bff97ebc9ef69856e0feac7c8fe10f3300d180c1a1684612acd4651"
        assertNull(IsoBootWarning.identify(isoSize, earlier))
        assertNull(IsoBootWarning.identify(isoSize, standard.dropLast(1) + "0"))
        assertNull(IsoBootWarning.identify(isoSize - 1, standard))
        val zip = "a2565c81c1303fe46d30558ee406c45cf921f92a127cca3ed1ea54d2da89bfeb"
        assertNull(IsoBootWarning.identify(isoSize, zip))
    }

    @Test
    fun `selecting any other size never opens the document for a probe`() {
        for (size in listOf(-1L, 0L, isoSize - 1, isoSize + 1, 20_295_680L, Long.MAX_VALUE)) {
            assertNull(IsoBootWarning.inspect(size) { throw AssertionError("Unexpected read of $size bytes") })
        }
    }

    @Test
    fun `unrelated image with matching size is read in chunks and closed without a warning`() {
        var closed = false
        val input = object : ByteArrayInputStream(ByteArray(isoSize.toInt())) {
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                assertTrue(len <= 64 * 1024)
                return super.read(b, off, minOf(len, 3131))
            }

            override fun close() {
                closed = true
            }
        }
        assertNull(IsoBootWarning.inspect(isoSize) { input })
        assertEquals(0, input.available())
        assertTrue(closed)
    }

    @Test
    fun `misreported size cannot trigger unbounded reads`() {
        val input = ByteArrayInputStream(ByteArray(isoSize.toInt() + 1024))
        assertNull(IsoBootWarning.inspect(isoSize) { input })
        assertEquals(1023, input.available())
        assertNull(IsoBootWarning.inspect(isoSize) { ByteArrayInputStream(byteArrayOf(1)) })
    }

    @Test
    fun `provider failures do not block selection and cancellation propagates`() {
        var closed = false
        val broken = object : InputStream() {
            override fun read(): Int = throw IOException("Provider failed")
            override fun close() {
                closed = true
            }
        }
        assertNull(IsoBootWarning.inspect(isoSize) { broken })
        assertTrue(closed)
        assertNull(IsoBootWarning.inspect(isoSize) { null })
        assertNull(IsoBootWarning.inspect(isoSize) { throw SecurityException("Grant expired") })
        assertThrows(CancellationException::class.java) {
            IsoBootWarning.inspect(isoSize) { throw CancellationException() }
        }
    }
}
