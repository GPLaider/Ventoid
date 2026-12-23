package com.ventoid.app.usb

import com.ventoid.app.MemoryBlockDeviceDriver
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.Closeable
import java.io.IOException

class UsbResourceGuardTest {

    @Test
    fun `BlockDeviceSession close runs once even when it throws`() {
        var closeCalls = 0
        val closeFailure = IOException("close failed")
        val session = BlockDeviceSession(
            MemoryBlockDeviceDriver(sizeBytes = 512L, blockSize = 512),
            Closeable {
                closeCalls++
                throw closeFailure
            },
        )

        val thrown = assertThrows<IOException> { session.close() }
        assertSame(closeFailure, thrown)
        session.close()
        assertEquals(1, closeCalls)
    }

    @Test
    fun `use keeps original failure and suppresses close failure`() {
        val original = IOException("body failed")
        val closeFailure = IOException("close failed")
        var closed = false
        val session = BlockDeviceSession(
            MemoryBlockDeviceDriver(sizeBytes = 512L, blockSize = 512),
            Closeable {
                closed = true
                throw closeFailure
            },
        )

        val thrown = assertThrows<IOException> {
            session.use {
                throw original
            }
        }
        assertTrue(closed)
        assertSame(original, thrown)
        assertSame(closeFailure, thrown.suppressed.single())
    }

    @Test
    fun `closeOnFailure closes the resource on AssertionError`() {
        var closed = false
        val original = AssertionError("operation failed")

        val thrown = assertThrows<AssertionError> {
            closeOnFailure(
                close = { closed = true },
                operation = { throw original },
            )
        }

        assertTrue(closed)
        assertSame(original, thrown)
    }

    @Test
    fun `closeOnFailure closes the resource and preserves the original failure`() {
        var closed = false
        val original = IOException("init failed")

        val thrown = assertThrows<IOException> {
            closeOnFailure(
                close = { closed = true },
                operation = { throw original },
            )
        }

        assertTrue(closed)
        assertSame(original, thrown)
    }

    @Test
    fun `closeOnFailure suppresses close failure on the original failure`() {
        val original = IOException("init failed")
        val closeFailure = IOException("close failed")

        val thrown = assertThrows<IOException> {
            closeOnFailure(
                close = { throw closeFailure },
                operation = { throw original },
            )
        }

        assertSame(original, thrown)
        assertSame(closeFailure, thrown.suppressed.single())
    }
}
