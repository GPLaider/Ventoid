package com.ventoid.app.copy

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

class IsoCopyEngineTest {
    private class FakeTarget(
        private val failWriteAfterBytes: Int? = null,
        private val corruptReadbackByte: Boolean = false,
        private val renameSucceeds: Boolean = true,
        private val deleteSucceeds: Boolean = true,
        override val tempFileNameConfirmed: Boolean = true,
    ) : IsoCopyTarget {
        override val tempFileName: String = "test.iso.ventoid-part"

        var tempExists = false
        var outputOpened = false
        var readbackOpened = false
        var deleteCalls = 0
        var commitCalls = 0
        var committedName: String? = null

        private val written = ByteArrayOutputStream()
        private var bytesWritten = 0

        override fun openOutput(): OutputStream {
            outputOpened = true
            tempExists = true
            written.reset()
            bytesWritten = 0
            return object : OutputStream() {
                private var closed = false

                override fun write(byte: Int) {
                    if (closed) throw IOException("closed")
                    checkLimit(1)
                    written.write(byte)
                }

                override fun write(bytes: ByteArray, offset: Int, length: Int) {
                    if (closed) throw IOException("closed")
                    checkLimit(length)
                    written.write(bytes, offset, length)
                }

                private fun checkLimit(length: Int) {
                    val limit = failWriteAfterBytes
                    if (limit != null && bytesWritten + length > limit) {
                        throw IOException("simulated write failure")
                    }
                    bytesWritten += length
                }

                override fun close() {
                    closed = true
                }
            }
        }

        override fun openReadbackInput(): InputStream {
            readbackOpened = true
            val data = written.toByteArray()
            if (corruptReadbackByte && data.isNotEmpty()) {
                data[0] = (data[0].toInt() xor 0xFF).toByte()
            }
            return ByteArrayInputStream(data)
        }

        override fun commitRename(finalFileName: String): Boolean {
            commitCalls++
            if (!renameSucceeds) return false
            committedName = finalFileName
            tempExists = false
            return true
        }

        override fun deleteTemp(): Boolean {
            deleteCalls++
            if (!deleteSucceeds) return false
            tempExists = false
            return true
        }
    }

    private fun payload(size: Int = 20): ByteArray = ByteArray(size) { (it * 7 + 3).toByte() }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString(separator = "") { byte -> "%02x".format(Locale.US, byte) }
            .uppercase(Locale.US)

    @Test
    fun `default options copy without readback verification`() {
        val bytes = payload()
        val target = FakeTarget()
        val progress = mutableListOf<IsoCopyProgress>()

        val result = IsoCopyEngine.copy(
            sourceName = "test.iso",
            sourceSizeBytes = bytes.size.toLong(),
            openSource = { ByteArrayInputStream(bytes) },
            target = target,
            options = IsoCopyOptions(),
            chunkSizeBytes = 4,
            onProgress = { progress += it },
        )

        assertEquals("test.iso", result.finalFileName)
        assertEquals(bytes.size.toLong(), result.bytesCopied)
        assertEquals(sha256(bytes), result.sourceSha256)
        assertFalse(result.readbackVerified)
        assertNull(result.expectedSha256Matched)
        assertTrue(target.outputOpened)
        assertFalse(target.readbackOpened)
        assertEquals("test.iso", target.committedName)
        assertFalse(target.tempExists)
        assertTrue(progress.isNotEmpty())
        assertTrue(progress.all { it.phase == IsoCopyPhase.COPYING })
        assertEquals(bytes.size.toLong(), progress.last().bytesProcessed)
        assertEquals(bytes.size.toLong(), progress.last().totalBytes)
    }

    @Test
    fun `opt-in readback verification emits verifying progress`() {
        val bytes = payload()
        val target = FakeTarget()
        val progress = mutableListOf<IsoCopyProgress>()

        val result = IsoCopyEngine.copy(
            sourceName = "test.iso",
            sourceSizeBytes = bytes.size.toLong(),
            openSource = { ByteArrayInputStream(bytes) },
            target = target,
            options = IsoCopyOptions(verifyReadback = true),
            chunkSizeBytes = 4,
            onProgress = { progress += it },
        )

        assertTrue(result.readbackVerified)
        assertNull(result.expectedSha256Matched)
        assertTrue(target.readbackOpened)
        assertEquals("test.iso", target.committedName)
        assertTrue(progress.any { it.phase == IsoCopyPhase.COPYING })
        assertTrue(progress.any { it.phase == IsoCopyPhase.VERIFYING })
        val last = progress.last()
        assertEquals(IsoCopyPhase.VERIFYING, last.phase)
        assertEquals(bytes.size.toLong(), last.bytesProcessed)
        assertEquals(bytes.size.toLong(), last.totalBytes)
    }

    @Test
    fun `expected sha256 match is reported`() {
        val bytes = payload()
        val target = FakeTarget()

        val result = IsoCopyEngine.copy(
            sourceName = "test.iso",
            sourceSizeBytes = bytes.size.toLong(),
            openSource = { ByteArrayInputStream(bytes) },
            target = target,
            options = IsoCopyOptions(expectedSha256 = sha256(bytes).lowercase(Locale.US)),
            chunkSizeBytes = 8,
        )

        assertEquals(true, result.expectedSha256Matched)
        assertFalse(result.readbackVerified)
        assertFalse(target.readbackOpened)
    }

    @Test
    fun `expected sha256 mismatch cleans partial file and fails`() {
        val bytes = payload()
        val target = FakeTarget()

        val error = assertThrows(IsoCopyVerificationException::class.java) {
            IsoCopyEngine.copy(
                sourceName = "test.iso",
                sourceSizeBytes = bytes.size.toLong(),
                openSource = { ByteArrayInputStream(bytes) },
                target = target,
                options = IsoCopyOptions(expectedSha256 = "0".repeat(64)),
                chunkSizeBytes = 8,
            )
        }

        assertTrue(error.partialCleaned)
        assertEquals(target.tempFileName, error.partialName)
        assertTrue(target.deleteCalls > 0)
        assertFalse(target.tempExists)
        assertNull(target.committedName)
        assertEquals(0, target.commitCalls)
    }

    @Test
    fun `declared source size mismatch cleans partial file and fails`() {
        val bytes = payload(10)
        val target = FakeTarget()

        val error = assertThrows(IsoCopyVerificationException::class.java) {
            IsoCopyEngine.copy(
                sourceName = "test.iso",
                sourceSizeBytes = bytes.size.toLong() + 1L,
                openSource = { ByteArrayInputStream(bytes) },
                target = target,
                chunkSizeBytes = 4,
            )
        }

        assertTrue(error.partialCleaned)
        assertFalse(target.tempExists)
        assertEquals(0, target.commitCalls)
    }

    @Test
    fun `mid-copy cancellation cleans temp and does not commit`() {
        val bytes = payload(40)
        val target = FakeTarget()
        val cancel = AtomicBoolean(false)

        val error = assertThrows(IsoCopyCancelledException::class.java) {
            IsoCopyEngine.copy(
                sourceName = "test.iso",
                sourceSizeBytes = bytes.size.toLong(),
                openSource = { ByteArrayInputStream(bytes) },
                target = target,
                chunkSizeBytes = 8,
                isCancelled = { cancel.get() },
                onProgress = { progress ->
                    if (progress.phase == IsoCopyPhase.COPYING && progress.bytesProcessed >= 8L) {
                        cancel.set(true)
                    }
                },
            )
        }

        assertTrue(error.partialCleaned)
        assertEquals(target.tempFileName, error.partialName)
        assertTrue(target.deleteCalls > 0)
        assertFalse(target.tempExists)
        assertEquals(0, target.commitCalls)
        assertFalse(target.readbackOpened)
    }

    @Test
    fun `mid-verify cancellation cleans temp and does not commit`() {
        val bytes = payload(40)
        val target = FakeTarget()
        val cancel = AtomicBoolean(false)
        val progressSeen = mutableListOf<IsoCopyProgress>()

        val error = assertThrows(IsoCopyCancelledException::class.java) {
            IsoCopyEngine.copy(
                sourceName = "test.iso",
                sourceSizeBytes = bytes.size.toLong(),
                openSource = { ByteArrayInputStream(bytes) },
                target = target,
                options = IsoCopyOptions(verifyReadback = true),
                chunkSizeBytes = 8,
                isCancelled = { cancel.get() },
                onProgress = { progress ->
                    progressSeen += progress
                    if (progress.phase == IsoCopyPhase.VERIFYING && progress.bytesProcessed >= 8L) {
                        cancel.set(true)
                    }
                },
            )
        }

        assertTrue(error.partialCleaned)
        assertEquals(target.tempFileName, error.partialName)
        assertTrue(progressSeen.any { it.phase == IsoCopyPhase.VERIFYING })
        assertTrue(target.readbackOpened)
        assertTrue(target.deleteCalls > 0)
        assertFalse(target.tempExists)
        assertEquals(0, target.commitCalls)
    }

    @Test
    fun `cancellation before opening source cleans temp`() {
        val bytes = payload(10)
        val target = FakeTarget()

        val error = assertThrows(IsoCopyCancelledException::class.java) {
            IsoCopyEngine.copy(
                sourceName = "test.iso",
                sourceSizeBytes = bytes.size.toLong(),
                openSource = { ByteArrayInputStream(bytes) },
                target = target,
                isCancelled = { true },
            )
        }

        assertTrue(error.partialCleaned)
        assertTrue(target.deleteCalls > 0)
        assertFalse(target.outputOpened)
        assertEquals(0, target.commitCalls)
    }

    @Test
    fun `write IOException cleans temp and wraps partial state`() {
        val bytes = payload(20)
        val target = FakeTarget(failWriteAfterBytes = 10)

        val error = assertThrows(IsoCopyIOException::class.java) {
            IsoCopyEngine.copy(
                sourceName = "test.iso",
                sourceSizeBytes = bytes.size.toLong(),
                openSource = { ByteArrayInputStream(bytes) },
                target = target,
                chunkSizeBytes = 4,
            )
        }

        assertEquals("simulated write failure", error.message)
        assertTrue(error.cause is IOException)
        assertTrue(error.partialCleaned)
        assertEquals(target.tempFileName, error.partialName)
        assertFalse(target.tempExists)
        assertTrue(target.deleteCalls > 0)
        assertEquals(0, target.commitCalls)
    }

    @Test
    fun `write IOException reports uncleaned partial when delete fails`() {
        val bytes = payload(20)
        val target = FakeTarget(failWriteAfterBytes = 10, deleteSucceeds = false)

        val error = assertThrows(IsoCopyIOException::class.java) {
            IsoCopyEngine.copy(
                sourceName = "test.iso",
                sourceSizeBytes = bytes.size.toLong(),
                openSource = { ByteArrayInputStream(bytes) },
                target = target,
                chunkSizeBytes = 4,
            )
        }

        assertFalse(error.partialCleaned)
        assertEquals(target.tempFileName, error.partialName)
        assertTrue(target.tempExists)
        assertTrue(target.deleteCalls > 0)
        assertEquals(0, target.commitCalls)
    }

    @Test
    fun `unconfirmed temp name is withheld when delete fails`() {
        val bytes = payload(20)
        val target = FakeTarget(
            failWriteAfterBytes = 10,
            deleteSucceeds = false,
            tempFileNameConfirmed = false,
        )

        val error = assertThrows(IsoCopyIOException::class.java) {
            IsoCopyEngine.copy(
                sourceName = "test.iso",
                sourceSizeBytes = bytes.size.toLong(),
                openSource = { ByteArrayInputStream(bytes) },
                target = target,
                chunkSizeBytes = 4,
            )
        }

        assertFalse(error.partialCleaned)
        assertEquals("", error.partialName)
        assertTrue(target.tempExists)
        assertTrue(target.deleteCalls > 0)
    }

    @Test
    fun `open IOException reports partial cleanup state`() {
        val target = FakeTarget()

        val error = assertThrows(IsoCopyIOException::class.java) {
            IsoCopyEngine.copy(
                sourceName = "test.iso",
                sourceSizeBytes = 20L,
                openSource = { throw IOException("simulated open failure") },
                target = target,
                chunkSizeBytes = 4,
            )
        }

        assertEquals("simulated open failure", error.message)
        assertTrue(error.partialCleaned)
        assertEquals(target.tempFileName, error.partialName)
        assertTrue(target.deleteCalls > 0)
        assertEquals(0, target.commitCalls)
    }

    @Test
    fun `readback corruption is detected and cleans temp`() {
        val bytes = payload(20)
        val target = FakeTarget(corruptReadbackByte = true)

        val error = assertThrows(IsoCopyVerificationException::class.java) {
            IsoCopyEngine.copy(
                sourceName = "test.iso",
                sourceSizeBytes = bytes.size.toLong(),
                openSource = { ByteArrayInputStream(bytes) },
                target = target,
                options = IsoCopyOptions(verifyReadback = true),
                chunkSizeBytes = 4,
            )
        }

        assertTrue(error.partialCleaned)
        assertTrue(target.readbackOpened)
        assertTrue(target.deleteCalls > 0)
        assertFalse(target.tempExists)
        assertEquals(0, target.commitCalls)
    }

    @Test
    fun `rename failure cleans temp and throws IsoCopyIOException`() {
        val bytes = payload(12)
        val target = FakeTarget(renameSucceeds = false)

        val error = assertThrows(IsoCopyIOException::class.java) {
            IsoCopyEngine.copy(
                sourceName = "test.iso",
                sourceSizeBytes = bytes.size.toLong(),
                openSource = { ByteArrayInputStream(bytes) },
                target = target,
                chunkSizeBytes = 4,
            )
        }

        assertEquals("Could not finalize destination file", error.message)
        assertTrue(error.partialCleaned)
        assertEquals(target.tempFileName, error.partialName)
        assertEquals(IsoCopyIOException::class.java, error.javaClass)
        assertEquals(1, target.commitCalls)
        assertTrue(target.deleteCalls > 0)
        assertFalse(target.tempExists)
        assertNull(target.committedName)
    }

    @Test
    fun `rename failure reports uncleaned partial when delete fails`() {
        val bytes = payload(12)
        val target = FakeTarget(renameSucceeds = false, deleteSucceeds = false)

        val error = assertThrows(IsoCopyIOException::class.java) {
            IsoCopyEngine.copy(
                sourceName = "test.iso",
                sourceSizeBytes = bytes.size.toLong(),
                openSource = { ByteArrayInputStream(bytes) },
                target = target,
                chunkSizeBytes = 4,
            )
        }

        assertFalse(error.partialCleaned)
        assertEquals(target.tempFileName, error.partialName)
        assertTrue(target.tempExists)
        assertEquals(1, target.commitCalls)
        assertNull(target.committedName)
    }
}
