package io.github.gplaider.libusboid

import org.junit.Assert.*
import org.junit.Test

class ReadbackWindowTest {
    @Test fun usesOnlyCompleteVerifiedSamplesAndPrefersSmallNearTies() {
        val p = ReadbackWindow(131072, 1048576, 512)
        p.verified(4096, 1)
        p.verified(131072, 0)
        assertEquals(16384, p.requestBytes)
        p.verified(131072, 100)
        assertEquals(65536, p.requestBytes)
        p.verified(131072, 60)
        assertEquals(131072, p.requestBytes)
        p.verified(131072, 55)
        assertFalse(p.measuring)
        assertEquals(65536, p.requestBytes)
    }

    @Test fun stopsAfterSevereSlowdownAndRespectsCaps() {
        val p = ReadbackWindow(131072, 1048576, 512)
        p.verified(131072, 100)
        p.verified(131072, 300)
        assertFalse(p.measuring)
        assertEquals(16384, p.requestBytes)
        assertFalse(ReadbackWindow(16384, 1048576, 512).measuring)
        val capped = ReadbackWindow(131072, 65536, 512)
        capped.verified(65536, 100)
        capped.verified(65536, 40)
        assertFalse(capped.measuring)
        assertEquals(65536, capped.requestBytes)
    }

    private class Probe(
        val disk: FakeUsbStoragePipe = FakeUsbStoragePipe(lastBlockAddress = 8191),
        override val maxReadRequestBytes: Int = 131072,
    ) : UsbBulkPipe by disk, BulkReadLimit {
        val reads = mutableListOf<Int>()
        var fail = ""
        override fun bulkIn(buffer: ByteArray, offset: Int, length: Int, timeoutMs: Int): Int {
            val n = disk.bulkIn(buffer, offset, length, timeoutMs)
            if (length >= 512) reads.add(length)
            if (length == 65536) {
                if (fail == "short") return n - 1
                if (fail == "corrupt") buffer[offset + n - 1] = 42
            }
            return n
        }
    }

    @Test fun readsEveryByteOnceWithoutChangingOrdinaryReadLimits() {
        for (cap in listOf(16384, 65536, 131072)) {
            val pipe = Probe(maxReadRequestBytes = cap)
            ScsiBlockDevice(pipe).use { dev ->
                dev.init()
                dev.enableAdaptiveReadback()
                val bytes = 1048576 + 512
                dev.writeAdaptiveBatchedVerified(8, ByteArray(bytes + 7) { it.toByte() }, 7, bytes)
                assertEquals(bytes, pipe.reads.sum())
                assertTrue(pipe.reads.all { it <= cap })
                val limit = dev.readbackChunkBytes
                dev.enableAdaptiveReadback()
                assertEquals(limit, dev.readbackChunkBytes)
                pipe.reads.clear()
                dev.readBlocks(8, ByteArray(65536))
                assertEquals(List(4) { 16384 }, pipe.reads)
                assertEquals(1, pipe.disk.flushCount)
            }
        }
    }

    @Test fun tunedReadbackFailureFaultsWithoutRepeatingWrites() {
        for (failure in listOf("short", "corrupt")) {
            val pipe = Probe().apply { fail = failure }
            ScsiBlockDevice(pipe).use { dev ->
                dev.init()
                dev.enableAdaptiveReadback()
                val e = assertThrows(WriteUncertainException::class.java) {
                    dev.writeAdaptiveBatchedVerified(8, ByteArray(524288))
                }
                if (failure == "corrupt") assertTrue(e.cause!!.message!!.contains("LBA 391"))
                assertTrue(dev.isFaulted)
                assertEquals(524288, pipe.disk.commands.filter { it.opcode == Scsi.WRITE_10 }.sumOf { it.dataLength })
                assertThrows(TransportFaultedException::class.java) { dev.readBlocks(0, ByteArray(512)) }
            }
        }
    }

    @Test fun refusesCustomInBeforeWriting() {
        val p = Probe()
        ScsiBlockDevice(p, ScsiBlockDeviceConfig(maxInChunkBytes = 8192)).use {
            it.init()
            assertThrows(IllegalArgumentException::class.java) { it.enableAdaptiveReadback() }
            assertTrue(p.disk.blocks.isEmpty())
        }
    }
}
