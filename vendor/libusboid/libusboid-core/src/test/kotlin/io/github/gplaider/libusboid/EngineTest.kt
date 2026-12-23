package io.github.gplaider.libusboid

import java.io.ByteArrayOutputStream
import java.io.IOException
import org.junit.Assert.*
import org.junit.Test

class EngineTest {
    private fun open(pipe: FakeUsbStoragePipe, limit: Int = 2048) =
        ScsiBlockDevice(pipe, ScsiBlockDeviceConfig(maxReadBlocksPerCommand = limit, cswRetryDelayMs = 0))
            .apply { init() }

    @Test fun sequentialTailAndCursor() {
        val pipe = FakeUsbStoragePipe()
        val disk = open(pipe, 4)
        val payload = ByteArray(9 * 512) { (it / 512 + 1).toByte() }
        disk.seek(512)
        disk.writeVerified(7, payload)
        val out = ByteArrayOutputStream()
        pipe.commands.clear()
        assertEquals(payload.size.toLong(), disk.readTo(out, 7, 9))
        assertArrayEquals(payload, out.toByteArray())
        assertEquals(listOf(2048, 2048, 512), pipe.commands.map { it.dataLength })
        assertEquals(512L, disk.positionBytes)
        assertEquals(0L, disk.readTo(out, disk.blockCount, 0))
        assertThrows(IllegalArgumentException::class.java) { disk.readTo(out, 1, Long.MAX_VALUE) }
    }

    @Test fun fullSliceInvalidatedOnLateFailure() {
        val pipe = FakeUsbStoragePipe()
        val disk = open(pipe, 1)
        pipe.blocks[0L] = ByteArray(512) { 1 }
        repeat(2) { pipe.bulkInOverrides.addLast { _, _, _ -> null } }
        pipe.bulkInOverrides.addLast { _, _, _ -> 0 }
        val dst = ByteArray(1540) { 7 }
        assertThrows(IOException::class.java) { disk.read(dst, 2, 1536) }
        assertArrayEquals(ByteArray(1540) { if (it in 2..1537) 0 else 7 }, dst)
        assertEquals(0L, disk.positionBytes)
    }

    @Test fun largeLbaWithTailAndOffset() {
        val pipe = FakeUsbStoragePipe(lastBlockAddress = 0x100000100L, reportedBlockSize = 4096)
        val disk = open(pipe)
        val data = ByteArray(17 * 4096 + 4) { (it * 37).toByte() }
        disk.writeVerified(0x100000000L, data, 2, data.size - 4, batchWrites = true)
        val writes = pipe.commands.filter { it.opcode == Scsi.WRITE_16 }
        assertEquals(listOf(65536,4096), writes.map { it.dataLength })
        assertEquals(1, pipe.flushCount)
        assertArrayEquals(data.copyOfRange(2,4098),pipe.blocks[0x100000000L])
        assertTrue(pipe.outChunkSizes.all { it <= 4096 })
        assertEquals(0L, disk.positionBytes)
    }

    @Test fun strictFlushFailureLatches() {
        val p = FakeUsbStoragePipe().apply { unsupportedSyncCache = true }
        val d = open(p)
        assertThrows(WriteUncertainException::class.java) { d.writeVerified(0, ByteArray(8192)) }
        assertEquals(2, p.commands.count { it.opcode == Scsi.WRITE_10 })
        assertTrue(d.isFaulted)
        assertThrows(TransportFaultedException::class.java) { d.flush() }
    }

    @Test fun readbackMismatchLatchesAndReportsLba() {
        val p = FakeUsbStoragePipe()
        val d = open(p)
        p.customCommandHandler = { c ->
            if (c.opcode == Scsi.READ_10) p.blocks[12L]!![3] = 42
            null
        }
        val e = assertThrows(WriteUncertainException::class.java) {
            d.writeVerified(10, ByteArray(65536), batchWrites = true)
        }
        val found = e.cause as ReadbackMismatchException
        assertEquals(12L * 512 + 3, found.byteOffset)
        assertEquals(12L, found.lba)
        assertEquals(10L, e.lba)
        assertEquals(128, e.blocks)
        assertTrue(found.message!!.contains("LBA 12"))
        assertEquals(1, p.commands.count { it.opcode == Scsi.WRITE_10 })
        assertThrows(TransportFaultedException::class.java) { d.readBlocks(0, ByteArray(512)) }
    }

    @Test fun shortOutNeverSendsRemainder() {
        val p = FakeUsbStoragePipe()
        val d = open(p)
        p.bulkOutOverrides.addLast { _,_,_ -> null }
        p.bulkOutOverrides.addLast { _,_,_ -> 512 }
        assertThrows(WriteUncertainException::class.java) {
            d.writeVerified(0, ByteArray(65536), batchWrites = true)
        }
        assertTrue(p.outChunkSizes.isEmpty())
        assertTrue(d.isFaulted)
    }

    @Test fun repeatedCalibrationDoesNotProbeAgain() {
        val p = FakeUsbStoragePipe()
        val d = open(p)
        val first = d.tuneReads()
        val count = p.commands.size
        assertEquals(first,d.tuneReads())
        assertEquals(count,p.commands.size)
    }

    @Test fun invalidRangeRejectedBeforeWriting() {
        val p = FakeUsbStoragePipe()
        val d = open(p)
        assertThrows(IOException::class.java) {
            d.writeVerified(1023, ByteArray(1024), batchWrites = true)
        }
        assertFalse(p.commands.any { it.opcode == Scsi.WRITE_10 })
        assertFalse(d.isFaulted)
    }
}
