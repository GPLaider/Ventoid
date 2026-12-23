package io.github.gplaider.libusboid

import java.io.IOException
import org.junit.Assert.*
import org.junit.Test

class ReadTuningTest {
    private class Probe(
        val fake: FakeUsbStoragePipe = FakeUsbStoragePipe(),
        override val maxReadRequestBytes: Int = 131072,
    ) : UsbBulkPipe by fake, BulkReadLimit {
        val lengths = mutableListOf<Int>()
        var corrupt = false
        var short = false
        var time = 0L
        var fixedLatency = false

        override fun bulkIn(buffer: ByteArray, offset: Int, length: Int, timeoutMs: Int): Int {
            val n = fake.bulkIn(buffer, offset, length, timeoutMs)
            if (length >= 512) {
                lengths += length
                time += if (fixedLatency) length.toLong() else 100L
                if (length > 16384 && corrupt) buffer[offset] = 1
                if (length > 16384 && short) return n - 1
            }
            return n
        }
    }

    @Test fun sessionLocalAndReadOnly() {
        val p = Probe()
        val d = ScsiBlockDevice(p)
        d.init()
        d.seek(512)
        assertEquals(16384, d.readChunkBytes)
        assertEquals(131072, d.tuneReads { p.time })
        assertEquals(512L, d.positionBytes)
        assertTrue(p.fake.commands.none { it.opcode == Scsi.WRITE_10 || it.opcode == Scsi.WRITE_16 })
        p.lengths.clear()
        d.readBlocks(0, ByteArray(131072 + 512))
        assertEquals(listOf(131072, 512), p.lengths)
        d.writeBlocks(1, ByteArray(8192))
        assertEquals(listOf(4096, 4096), p.fake.outChunkSizes)
        d.close()
        assertEquals(16384, ScsiBlockDevice(Probe()).readChunkBytes)
    }

    @Test fun stableSpeedKeepsSmallRequests() {
        val p = Probe().apply { fixedLatency = true }
        val d = ScsiBlockDevice(p).apply { init() }
        assertEquals(16384, d.tuneReads { p.time })
    }

    @Test fun platformLimitSkipsProbes() {
        val p = Probe(maxReadRequestBytes = 16384)
        val d = ScsiBlockDevice(p).apply { init() }
        assertEquals(16384, d.tuneReads())
        assertTrue(p.lengths.isEmpty())
    }

    @Test fun rejectsCorruptionAndCloses() {
        val p = Probe().apply { corrupt = true }
        val d = ScsiBlockDevice(p).apply { init() }
        assertThrows(IOException::class.java) { d.tuneReads() }
        assertTrue(p.fake.closed)
        assertTrue(p.fake.released)
        assertEquals(16384, d.readChunkBytes)
    }

    @Test fun shortResponseStopsBeforeNextDataRequest() {
        val p = Probe().apply { short = true }
        val d = ScsiBlockDevice(p).apply { init() }
        assertThrows(IOException::class.java) { d.tuneReads() }
        assertEquals(1, p.lengths.count { it > 16384 })
        assertTrue(p.fake.closed)
    }

    @Test fun customChunkIsPreserved() {
        val d = ScsiBlockDevice(Probe(), ScsiBlockDeviceConfig(maxInChunkBytes = 8192))
        d.init()
        assertThrows(IllegalArgumentException::class.java) { d.tuneReads() }
        assertEquals(8192, d.readChunkBytes)
    }
}
