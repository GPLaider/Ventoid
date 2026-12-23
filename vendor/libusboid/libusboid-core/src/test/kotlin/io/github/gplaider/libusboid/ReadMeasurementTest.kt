package io.github.gplaider.libusboid

import java.io.IOException
import org.junit.Assert.*
import org.junit.Test

class ReadMeasurementTest {
    private class Target(
        val fake: FakeUsbStoragePipe = FakeUsbStoragePipe(lastBlockAddress = 16383),
        val corrupt: Boolean = false,
    ) : UsbBulkPipe by fake, BulkReadLimit {
        override val maxReadRequestBytes = 1048576
        override fun bulkIn(buffer: ByteArray, offset: Int, length: Int, timeoutMs: Int): Int {
            val n = fake.bulkIn(buffer, offset, length, timeoutMs)
            if (corrupt && length == 262144 && n > 0) buffer[offset] = (buffer[offset].toInt() xor 1).toByte()
            return n
        }
    }

    @Test fun readsOnlyAndPreservesCursorAndLimits() {
        val target = Target()
        target.fake.setBlock(0, ByteArray(512) { 13 })
        target.fake.setBlock(16383, ByteArray(512) { 47 })
        ScsiBlockDevice(target, ScsiBlockDeviceConfig(maxReadBlocksPerCommand = 4096)).use { disk ->
            disk.init()
            disk.seek(1024)
            var count = 0
            val measurements = disk.compareReadRequests(1048576) { _, done, total ->
                assertEquals(count++, done)
                assertEquals(30, total)
            }
            assertEquals(30, count)
            assertEquals(listOf(16384, 65536, 131072, 262144, 1048576), measurements.map { it.requestBytes })
            assertTrue(measurements.all { it.mebibytesPerSecond > 0 && it.rounds == 5 && it.regionBytes == 2097152 })
            assertEquals(1024L, disk.positionBytes)
            assertEquals(16384, disk.readChunkBytes)
            assertTrue(target.fake.commands.all { it.opcode in listOf(Scsi.READ_10, Scsi.READ_CAPACITY_10, Scsi.TEST_UNIT_READY) })
            assertTrue(target.fake.outChunkSizes.isEmpty())
            assertEquals(0, target.fake.flushCount)
        }
    }

    @Test fun rotatedTrialsAndMedian() {
        val order = mutableListOf<Int>()
        val lbas = mutableListOf<Long>()
        var clock = 0L
        val result = compareStableRegions(512, 4096, 131072, 131072, 512, { n, _, _ -> order += n }, { clock }) {
            lba, data, offset, length, request ->
            lbas.add(lba)
            data.fill(lba.toByte(), offset, offset + length)
            clock += if (lba == 1920L) 1000000L else request.toLong()
        }
        assertEquals(listOf(0,16384,65536,131072,0,65536,131072,16384,0,131072,16384,65536), order)
        assertEquals(listOf(0L,1920L,3840L), lbas.distinct())
        assertTrue(result.all { it.medianNs == it.requestBytes.toLong() })
    }

    @Test fun mismatchAndCancellationCloseImmediately() {
        for (bad in listOf(true, false)) {
            val target = Target(corrupt = bad)
            val disk = ScsiBlockDevice(target)
            disk.init()
            val error = assertThrows(IOException::class.java) {
                disk.compareReadRequests(1048576) { size, _, _ -> if (!bad && size == 65536) throw IOException("cancel") }
            }
            assertTrue(error.message!!.contains(if (bad) "256 KiB" else "cancel"))
            assertTrue(target.fake.closed && target.fake.released && target.fake.outChunkSizes.isEmpty())
        }
    }

    @Test fun noImplicitPromotionOnRestrictedPipe() {
        val fake = FakeUsbStoragePipe()
        ScsiBlockDevice(fake).use {
            it.init()
            assertThrows(IllegalArgumentException::class.java) { it.compareReadRequests(262144) }
            assertFalse(fake.commands.any { cmd -> cmd.opcode == Scsi.READ_10 })
        }
    }
}
