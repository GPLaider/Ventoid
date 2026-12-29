package com.ventoid.app.operation

import io.github.gplaider.libusboid.CacheSyncUnsupportedException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class OperationErrorClassifierTest {
    @Test
    fun `classifies cache sync unsupported exception`() {
        val result = OperationErrorClassifier.classify(CacheSyncUnsupportedException("rejected"))
        assertEquals(ErrorCode.E_CACHE_SYNC, result.code)
        assertNull(result.sectorSizeBytes)
    }

    @Test
    fun `classifies unsupported sector size exception with sector size`() {
        val result = OperationErrorClassifier.classify(UnsupportedSectorSizeException(4096))
        assertEquals(ErrorCode.E_SECTOR_SIZE, result.code)
        assertEquals(4096, result.sectorSizeBytes)
    }

    @Test
    fun `classifies disconnected messages`() {
        assertEquals(
            ErrorCode.E_DISCONNECTED,
            OperationErrorClassifier.classify(IllegalStateException("USB drive detached")).code,
        )
        assertEquals(
            ErrorCode.E_DISCONNECTED,
            OperationErrorClassifier.classify(IllegalStateException("usb_disconnected")).code,
        )
    }

    @Test
    fun `classifies verification messages`() {
        assertEquals(
            ErrorCode.E_VERIFICATION,
            OperationErrorClassifier.classify(IllegalStateException("Readback checksum mismatch")).code,
        )
        assertEquals(
            ErrorCode.E_VERIFICATION,
            OperationErrorClassifier.classify(IllegalStateException("Final analysis could not confirm the bundled Ventoy version")).code,
        )
    }

    @Test
    fun `both final read-back failures are verification errors`() {
        for (message in listOf(
            "Read-back mismatch at absolute byte 512 (sector 1): expected 0xaa, found 0x0",
            "Read-back returned invalid buffer state at sector 1: position=0 limit=512 expected=512",
        )) {
            val failure = java.io.IOException("Could not complete update", java.io.IOException(message))
            assertEquals(ErrorCode.E_VERIFICATION, OperationErrorClassifier.classify(failure).code)
        }
    }

    @Test
    fun `a device label is not evidence of a capacity or verification problem`() {
        assertEquals(ErrorCode.E_UNKNOWN, OperationErrorClassifier.classify(java.io.IOException("Workspace unavailable")).code)
        for (label in listOf("Workspace disk", "Reserved Space", "Checksum", "DisConnected")) {
            val message = "Failed to open $label"
            val result = OperationErrorClassifier.classify(java.io.IOException(message))
            assertEquals(ErrorCode.E_UNKNOWN, result.code, label)
            assertEquals(message, result.rawMessage)
        }
    }

    @Test
    fun `classifies capacity messages`() {
        assertEquals(
            ErrorCode.E_CAPACITY,
            OperationErrorClassifier.classify(IllegalStateException("Drive is too small")).code,
        )
    }

    @Test
    fun `validates sector size and capacity before opening a writer`() {
        assertEquals(4096L, checkedCapacityBytes(8, 512))
        org.junit.jupiter.api.Assertions.assertThrows(UnsupportedSectorSizeException::class.java) {
            checkedCapacityBytes(8, 4096)
        }
        for (blocks in listOf(-1L, 0L, Long.MAX_VALUE / 512 + 1)) {
            val error = org.junit.jupiter.api.Assertions.assertThrows(java.io.IOException::class.java) {
                checkedCapacityBytes(blocks, 512)
            }
            assertEquals(ErrorCode.E_CAPACITY, OperationErrorClassifier.classify(error).code)
        }
    }

    @Test
    fun `classifies permission messages`() {
        assertEquals(ErrorCode.E_PERMISSION, OperationErrorClassifier.classify(java.io.IOException(SecurityException())).code)
        assertEquals(
            ErrorCode.E_PERMISSION,
            OperationErrorClassifier.classify(IllegalStateException("Could not claim interface 0")).code,
        )
    }

    @Test
    fun `classifies unknown failures`() {
        val result = OperationErrorClassifier.classify(IllegalStateException("something unexpected"))
        assertEquals(ErrorCode.E_UNKNOWN, result.code)
        assertEquals("something unexpected", result.rawMessage)
    }

    @Test
    fun `unwraps cause chains`() {
        val wrapped = IllegalStateException("outer", UnsupportedSectorSizeException(4096))
        val result = OperationErrorClassifier.classify(wrapped)
        assertEquals(ErrorCode.E_SECTOR_SIZE, result.code)
        assertEquals(4096, result.sectorSizeBytes)
        assertEquals("outer", result.rawMessage)
    }

    @Test
    fun `cycle in cause chain terminates safely`() {
        val first = RuntimeException("permission denied")
        val second = RuntimeException("wrapper", first)
        first.initCause(second)
        val result = OperationErrorClassifier.classify(first)
        assertEquals(ErrorCode.E_PERMISSION, result.code)
    }

    @Test
    fun `cause traversal stops before deep chains`() {
        var deepest: Throwable = IllegalStateException("claim interface failed")
        repeat(10) { deepest = IllegalStateException("wrapper-$it", deepest) }
        val result = OperationErrorClassifier.classify(deepest)
        assertEquals(ErrorCode.E_UNKNOWN, result.code)
    }

    @Test
    fun `formats detail with structured code and optional hint`() {
        val classified = ClassifiedError(ErrorCode.E_PERMISSION, rawMessage = "raw")
        assertEquals(
            "[E_PERMISSION] Could not open USB\nGrant permission",
            OperationErrorClassifier.formatDetail(classified, "Could not open USB", "Grant permission"),
        )
        assertEquals(
            "[E_PERMISSION] Could not open USB",
            OperationErrorClassifier.formatDetail(classified, "Could not open USB", "  "),
        )
        assertNotNull(classified.code.code)
    }
}
