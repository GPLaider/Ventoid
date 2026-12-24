package io.github.gplaider.libusboid

import java.io.IOException
import java.nio.ByteBuffer
import java.util.ArrayDeque
import java.util.concurrent.TimeoutException
import org.junit.Assert.*
import org.junit.Test

class VerifiedOutputTest {
    private val m = 1048576
    private enum class Failure {
        NONE, DENY, SUBMIT, TIMEOUT, LOST, OTHER, ZERO, SHORT, LIMIT, INTERRUPT, ERROR, RETIRE
    }

    private class Rig(
        val media: FakeUsbStoragePipe = FakeUsbStoragePipe(lastBlockAddress = 65535L),
        val failure: Failure = Failure.NONE,
        val at: Int = 1,
        val open: Boolean = true,
    ) : UsbBulkPipe by media, BulkReadLimit, BulkWriteLimit, BulkReadQueueProvider, BulkWriteRequestProvider {
        override val maxReadRequestBytes = 2097152
        override val maxWriteRequestBytes = 4194304
        var submits = 0
        var complete = 0
        var retired = 0
        var released = 0
        var queueCloses = 0
        var corrupt = false
        val pending = ArrayDeque<ByteBuffer>()
        val inPayloads = mutableListOf<Int>()
        var sent: ByteBuffer? = null
        var wrappers = 0

        private fun current() = if (submits == at) failure else Failure.NONE

        override fun bulkOut(buffer: ByteArray, offset: Int, length: Int, timeoutMs: Int): Int {
            check(sent == null && pending.isEmpty())
            check(length == 31) { "Unexpected synchronous data OUT" }
            wrappers++
            return media.bulkOut(buffer, offset, length, timeoutMs)
        }
        override fun openWriteRequest(): BulkWriteRequest? = if (!open) null else object : BulkWriteRequest {
            override val request = Any()
            override fun submit(buffer: ByteBuffer): Boolean {
                check(pending.isEmpty() && sent == null && retired == 0 && released == 0)
                check(buffer.isDirect && buffer.position() == 0 && buffer.limit() in 512..4194304)
                sent = buffer
                submits++
                val data = ByteArray(buffer.remaining())
                buffer.get(data)
                // Even a declined submission is allowed to have reached the medium.
                check(media.bulkOut(data, 0, data.size, 5291) == data.size)
                if (current() == Failure.SUBMIT) throw IOException("Uncertain submission")
                return current() != Failure.DENY
            }
            override fun waitFor(timeoutMs: Int): Any? {
                check(timeoutMs == 5291)
                val data = checkNotNull(sent)
                when (current()) {
                    Failure.TIMEOUT, Failure.RETIRE -> throw TimeoutException("late")
                    Failure.LOST -> return null
                    Failure.OTHER -> return Any()
                    Failure.ZERO -> data.position(0)
                    Failure.SHORT -> data.position(data.position() - 1)
                    Failure.LIMIT -> data.limit(data.limit() - 1)
                    Failure.INTERRUPT -> throw InterruptedException()
                    Failure.ERROR -> throw AssertionError("adapter")
                    else -> Unit
                }
                sent = null
                complete++
                return request
            }
            override fun retire() {
                retired++
                media.close()
                if (current() == Failure.RETIRE) throw IOException("cleanup")
            }
            override fun close() { released++ }
        }

        override fun openReadQueue(requestBytes: Int): BulkReadQueue {
            check(requestBytes == maxReadRequestBytes)
            return object : BulkReadQueue {
                override val depth = 2
                override fun enqueue(length: Int) {
                    check(sent == null && pending.size < depth && length in 1..requestBytes)
                    inPayloads.add(length)
                    val bytes = ByteArray(length)
                    check(media.bulkIn(bytes, 0, length, 5291) == length)
                    if (corrupt && length != 13) bytes[length - 1] = (bytes.last().toInt() xor 1).toByte()
                    pending.addLast(ByteBuffer.wrap(bytes))
                }
                override fun receive(timeoutMs: Int): ByteBuffer = pending.removeFirst()
                override fun close() { queueCloses++ }
            }
        }
        fun fresh() = ScsiBlockDevice(this, ScsiBlockDeviceConfig(
            maxReadBlocksPerCommand = 49152, timeoutMs = 5291, cswRetryDelayMs = 0,
        )).apply { init() }

        fun direct() = fresh().apply { enableDirectVerifiedWrites() }
    }

    @Test fun copiedSectionsRespectSliceOffsetsAndSectorTails() {
        for (sector in listOf(512, 4096)) {
            val rig = Rig(FakeUsbStoragePipe(lastBlockAddress = 65535, reportedBlockSize = sector))
            rig.direct().use { disk ->
                assertTrue(disk.supportsDirectVerifiedWrites)
                assertEquals(24 * m, disk.comparisonLimitBytes)
                assertEquals(8 * m, disk.verifiedWriteLimitBytes)
                val image = ByteArray(8 * m + 53) { (it * 31 + it / 257).toByte() }
                val original = image.clone()
                for ((i, n) in listOf(8 * m, 4 * m + sector, 16384, sector).withIndex()) {
                    val left = 11 + i
                    val pos = rig.media.commands.size
                    val base = (i + 1L) * 17
                    disk.writeVerifiedBatch(base, image, left, n)
                    val seen = rig.media.commands.drop(pos)
                    assertEquals(listOf(Scsi.WRITE_10, Scsi.SYNCHRONIZE_CACHE_10, Scsi.READ_10),
                        seen.map { it.opcode })
                    assertEquals(listOf(n, 0, n), seen.map { it.dataLength })
                    assertArrayEquals(image.copyOfRange(left, left + sector), rig.media.getBlock(base))
                    assertArrayEquals(image.copyOfRange(left + n - sector, left + n),
                        rig.media.getBlock(base + n / sector - 1))
                    assertEquals(rig.submits, rig.complete)
                    assertTrue(rig.pending.isEmpty())
                    assertEquals(0L, disk.positionBytes)
                }
                assertEquals(4, rig.media.flushCount)
                assertTrue(rig.media.outChunkSizes.all { it in 512..4*m && it % 512 == 0 })
                assertArrayEquals(original, image)
            }
            assertEquals(1, rig.released)
            assertEquals(1, rig.queueCloses)
            assertEquals(0, rig.retired)
        }
    }

    @Test fun anyAmbiguousCompletionLatchesTheEntireBatchWithoutRecoveryOrTraffic() {
        val image = ByteArray(8 * m) { it.toByte() }
        for (fault in Failure.values().drop(1)) for (at in 1..2) {
            val rig = Rig(failure = fault, at = at)
            rig.direct().use { disk ->
                val controls = rig.media.controlTransfers.size
                val frames = rig.wrappers
                val error = runCatching { disk.writeVerifiedBatch(7, image, 0, image.size) }.exceptionOrNull()
                assertEquals(fault == Failure.INTERRUPT, Thread.interrupted())
                if (fault == Failure.ERROR) assertTrue(error is AssertionError) else {
                    assertTrue("$fault@$at $error", error is WriteUncertainException)
                    if (fault == Failure.RETIRE) assertEquals("late", error?.cause?.message)
                }
                assertTrue(disk.isFaulted)
                assertFalse(disk.supportsDirectVerifiedWrites)
                assertThrows(IOException::class.java) { disk.writeVerifiedBatch(7, image, 0, 512) }
                assertThrows(IOException::class.java) { disk.compareVerifiedBatch(7, image, 0, 512) }
                assertThrows(IOException::class.java) { disk.flush() }
                assertEquals(controls, rig.media.controlTransfers.size)
                assertEquals(frames + 1, rig.wrappers)
                assertEquals(at, rig.submits)
                assertEquals(0, rig.media.flushCount)
                assertEquals(1, rig.retired)
                assertTrue(rig.media.closed)
            }
            assertEquals(1, rig.retired)
            assertEquals(0, rig.released)
            assertEquals(1, rig.queueCloses)
        }
    }

    @Test fun validDataCompletionDoesNotReplaceStatusFlushOrComparison() {
        for (failure in listOf("status", "sync", "compare")) {
            val rig = Rig()
            rig.direct().use { disk ->
                when (failure) {
                    "status" -> rig.media.nextCswTransform = { it.apply { set(8, 1) } }
                    "sync" -> rig.media.failSyncCacheMediumError = true
                    "compare" -> rig.corrupt = true
                }
                val image = ByteArray(4096) { 0x5a }
                assertThrows(WriteUncertainException::class.java) { disk.writeVerifiedBatch(8, image, 0, 4096) }
                assertTrue(disk.isFaulted)
                val before = rig.wrappers
                assertThrows(IOException::class.java) { disk.writeVerifiedBatch(8, image, 0, 4096) }
                assertEquals(before, rig.wrappers)
                assertEquals(1, rig.submits)
                assertEquals(1, rig.complete)
            }
        }
    }

    @Test fun dedicatedReadCheckNeverAsksForAnOutputEvenOnBadApiCalls() {
        val rig = Rig(open = false)
        rig.fresh().use { disk ->
            disk.enablePagedReadOnly()
            val data = ByteArray(8 * m)
            val before = rig.wrappers
            assertFalse(disk.supportsDirectVerifiedWrites)
            assertEquals(2 * m, disk.verifiedWriteLimitBytes)
            assertThrows(IllegalStateException::class.java) { disk.write(data, 0, 512) }
            assertThrows(IllegalStateException::class.java) { disk.writeBlocks(0, data, 0, 512) }
            assertThrows(IllegalStateException::class.java) { disk.writeVerifiedBatch(0, data, 0, 512) }
            assertThrows(IllegalStateException::class.java) { disk.enableDirectVerifiedWrites() }
            assertThrows(IllegalStateException::class.java) { disk.execute(Scsi.synchronizeCache10(), null, 0, false) }
            assertThrows(IllegalStateException::class.java) { disk.flush() }
            assertEquals(before, rig.wrappers)
            assertEquals(-1, disk.compareVerifiedBatch(0, data, 0, data.size))
            var pages = 1
            assertEquals(-1, disk.compareVerifiedPages(0, 24 * m, data) { pages++; data })
            assertEquals(3, pages)
            assertEquals(listOf(8 * m, 24 * m), rig.media.commands.takeLast(2).map { it.dataLength })
            assertEquals(0, rig.submits)
            assertEquals(0, rig.media.flushCount)
            assertTrue(rig.media.blocks.isEmpty())
        }
    }

    @Test fun dedicatedReadCheckUsesFirstResponsiveReadPortionWithoutOutFlushOrPassthrough() {
        val rig = Rig(open = false)
        rig.fresh().use { disk ->
            disk.enablePagedReadOnly()
            val data = ByteArray(8 * m)
            val before = rig.media.commands.size
            assertEquals(-1, disk.compareVerifiedBatch(0, data, 0, data.size))
            assertEquals(ResponsiveReadWindow().begin(8 * m).requestBytes, rig.inPayloads.first())
            val commands = rig.media.commands.drop(before)
            assertTrue(commands.all { it.opcode == Scsi.READ_10 })
            assertEquals(8 * m, commands.last().dataLength)
            assertEquals(0, rig.submits)
            assertEquals(0, rig.media.flushCount)
            assertTrue(rig.media.blocks.isEmpty())
            assertThrows(IllegalStateException::class.java) { disk.flush() }
            assertThrows(IllegalStateException::class.java) { disk.execute(Scsi.synchronizeCache10(), null, 0, false) }
        }
    }

    @Test fun readPreflightChecksTheSamePrefixThreeTimesAndClosesOnMismatchOrCancel() {
        for (problem in listOf("ok", "cancel", "mismatch", "pages")) {
            val rig = Rig(open = false)
            rig.fresh().use { disk ->
                disk.enablePagedReadOnly()
                val before = rig.media.commands.size
                val result = runCatching {
                    disk.checkPagedReads { completed ->
                        if (completed == 24 && problem == "cancel") throw IOException("cancel")
                        if (completed == 40 && problem == "mismatch") rig.media.setBlock(32768, ByteArray(512) { 1 })
                        if (completed == 48 && problem == "pages") rig.media.setBlock(49151, ByteArray(512) { 2 })
                    }
                }
                assertEquals(problem == "ok", result.isSuccess)
                if (problem == "mismatch" || problem == "pages") {
                    assertTrue(result.exceptionOrNull() is ReadbackMismatchException)
                }
                assertEquals(problem != "ok", rig.media.closed)
                val commands = rig.media.commands.drop(before)
                assertTrue(commands.all { it.opcode == Scsi.READ_10 })
                if (problem == "ok") assertEquals(List(12) { 2 * m } + List(3) { 8 * m } + 24 * m,
                    commands.map { it.dataLength })
                assertEquals(0, rig.submits)
                assertEquals(0, rig.media.flushCount)
            }
        }
    }

    @Test fun requireAllResourcesAndValidDirectViewsBeforeWriting() {
        val declined = Rig(open = false)
        assertThrows(IllegalStateException::class.java) { declined.direct() }
        assertTrue(declined.media.closed)
        assertEquals(1, declined.queueCloses)
        assertEquals(0, declined.submits)
        val rig = Rig()
        rig.direct().use { disk ->
            val before = rig.wrappers
            for (page in listOf(ByteBuffer.allocate(512), ByteBuffer.allocateDirect(511),
                ByteBuffer.allocateDirect(512).asReadOnlyBuffer(), ByteBuffer.allocateDirect(513).apply { position(1) })) {
                assertThrows(IllegalArgumentException::class.java) { disk.writeVerifiedDirectBatch(0, page, 512) }
            }
            assertEquals(before, rig.wrappers)
            assertFalse(disk.isFaulted)
            assertEquals(0, rig.submits)
        }
    }
}
