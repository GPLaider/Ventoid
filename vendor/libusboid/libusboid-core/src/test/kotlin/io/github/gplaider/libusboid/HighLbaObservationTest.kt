package io.github.gplaider.libusboid

import java.io.IOException
import java.nio.ByteBuffer
import org.junit.Assert.*
import org.junit.Test

class HighLbaObservationTest {
    private val blockSize = 512
    private val high = 1L shl 32

    @Test fun directObservationReadsSameRangesIn64KiBInPortions() {
        for (length in intArrayOf(4096, 131072)) {
            val media = FakeUsbStoragePipe(lastBlockAddress = high + 2047, reportedBlockSize = blockSize)
            val payload = ByteArray(length) { (it % 251).toByte() }
            for (i in 0 until length / blockSize) {
                media.setBlock(high + 7 + i, payload.copyOfRange(i * blockSize, (i + 1) * blockSize))
            }
            val inLengths = mutableListOf<Int>()
            ScsiBlockDevice(media).use { dev ->
                dev.init()
                media.commands.clear()
                val portions = if (length > 65536) listOf(65536, 65536) else listOf(length)
                repeat(portions.size + 1) {
                    media.bulkInOverrides.add { _, _, requested -> inLengths.add(requested); null }
                }
                val out = ByteArray(length)
                assertEquals(length, dev.readDirectObservation(high + 7, out, 0, length))
                assertArrayEquals(payload, out)
                val reads = media.commands.filter { it.opcode == Scsi.READ_10 || it.opcode == Scsi.READ_16 }
                assertEquals(1, reads.size)
                assertEquals(Scsi.READ_16, reads[0].opcode)
                assertEquals(high + 7, ByteBuffer.wrap(reads[0].cdb).getLong(2))
                assertEquals(length, reads[0].dataLength)
                assertEquals(portions + listOf(BulkOnlyConstants.CSW_SIZE), inLengths)
                assertEquals(0, media.commands.count { it.opcode == Scsi.WRITE_10 || it.opcode == Scsi.WRITE_16 })
            }
        }
    }

    @Test fun shortSecondDirectObservationPortionFailsWithoutStartingAWrite() {
        val length = 131072
        val media = FakeUsbStoragePipe(lastBlockAddress = high + 2047, reportedBlockSize = blockSize)
        val seen = mutableListOf<Int>()
        ScsiBlockDevice(media).use { dev ->
            dev.init()
            media.commands.clear()
            media.bulkInOverrides.add { _, _, requested -> seen.add(requested); null }
            media.bulkInOverrides.add { _, _, requested -> seen.add(requested); 1024 }
            val out = ByteArray(length) { 9 }
            assertThrows(IOException::class.java) {
                dev.readDirectObservation(high + 7, out, 0, length)
            }
            assertEquals(listOf(65536, 65536), seen)
            assertArrayEquals(ByteArray(length), out)
            assertEquals(0, media.commands.count { it.opcode == Scsi.WRITE_10 || it.opcode == Scsi.WRITE_16 })
        }
    }
}
