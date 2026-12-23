package io.github.gplaider.libusboid

import java.io.ByteArrayInputStream
import java.io.EOFException
import java.io.IOException
import org.junit.Assert.*
import org.junit.Test

class VerifiedStreamTest {
    private val batch = 2097152
    private class Source(bytes: ByteArray) : ByteArrayInputStream(bytes) {
        var closed = false
        var stall = false
        override fun close() { closed = true }
        override fun read(b: ByteArray, off: Int, len: Int): Int =
            if (stall) 0 else super.read(b, off, minOf(len, 3071))
    }

    @Test fun handlesFragmentsAndLeavesSuffixUnread() {
        val disk = FakeUsbStoragePipe(lastBlockAddress = 8191)
        val size = batch + 512
        val bytes = ByteArray(size + 17) { (it * 11).toByte() }
        val src = Source(bytes)
        val progress = mutableListOf<Long>()
        ScsiBlockDevice(disk).use { dev ->
            dev.init()
            dev.enableAdaptiveReadback()
            dev.seek(512)
            val total = dev.writeVerifiedFrom(src, 7, size / 512L) {
                progress += it
                assertEquals(progress.size, disk.flushCount)
                assertEquals(it, disk.commands.filter { cmd -> cmd.opcode == Scsi.READ_10 }.sumOf { cmd -> cmd.dataLength.toLong() })
            }
            assertEquals(listOf(batch.toLong(), size.toLong()), progress)
            assertEquals(size.toLong(), total)
            assertEquals(512L, dev.positionBytes)
            assertEquals(17, src.available())
            assertFalse(src.closed)
            assertArrayEquals(bytes.copyOfRange(batch, size), disk.blocks[4103L])
        }
    }

    @Test fun incompleteFinalBatchIsNeverWritten() {
        val disk = FakeUsbStoragePipe(lastBlockAddress = 8191)
        ScsiBlockDevice(disk).use { dev ->
            dev.init()
            val progress = mutableListOf<Long>()
            assertThrows(EOFException::class.java) {
                dev.writeVerifiedFrom(Source(ByteArray(batch + 511)), 0, 4097) { progress += it }
            }
            assertEquals(listOf(batch.toLong()), progress)
            assertEquals(4096, disk.blocks.size)
            assertFalse(dev.isFaulted)
        }
    }

    @Test fun rejectsImpossibleRangeAndNonProgress() {
        val disk = FakeUsbStoragePipe()
        val src = Source(ByteArray(512))
        ScsiBlockDevice(disk).use { dev ->
            dev.init()
            assertThrows(IllegalArgumentException::class.java) { dev.writeVerifiedFrom(src, 2, Long.MAX_VALUE) }
            assertEquals(0L, dev.writeVerifiedFrom(src, dev.blockCount, 0))
            assertEquals(512, src.available())
            src.stall = true
            assertThrows(IOException::class.java) { dev.writeVerifiedFrom(src, 0, 1) }
            assertTrue(disk.blocks.isEmpty())
        }
    }

    @Test fun noProgressAfterFailedFlush() {
        val disk = FakeUsbStoragePipe().apply { unsupportedSyncCache = true }
        ScsiBlockDevice(disk).use { dev ->
            dev.init()
            assertThrows(WriteUncertainException::class.java) {
                dev.writeVerifiedFrom(Source(ByteArray(512)), 0, 1) { fail("Premature progress") }
            }
            assertTrue(dev.isFaulted)
        }
    }

    @Test fun reusedCommandFrameClearsPaddingAndUpdatesTag() {
        val disk = FakeUsbStoragePipe()
        val transport = BulkOnlyTransport(disk)
        val frames = mutableListOf<ByteArray>()
        repeat(2) {
            disk.bulkOutOverrides.addLast { b, off, n -> frames.add(b.copyOfRange(off, off+n)); null }
        }
        transport.command(Scsi.read16(2, 1), ByteArray(512), 512, true)
        transport.command(Scsi.testUnitReady(), null, 0, false)
        assertEquals(2, frames.size)
        assertTrue(frames[0][4] != frames[1][4])
        assertTrue(frames[1].drop(21).all { it == 0.toByte() })
    }
}
