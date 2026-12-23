package io.github.gplaider.libusboid

import java.io.IOException
import org.junit.Assert.*
import org.junit.Test

class CompletionLengthTest {
    private val invalid = (0..12).toList() + listOf(14, Int.MAX_VALUE)

    @Test fun malformedStatusIsNotReplacedByALaterGoodCompletion() {
        for (phase in listOf(0, 1, 3)) for (count in invalid) {
            val pipe = FakeUsbStoragePipe()
            ScsiBlockDevice(pipe, ScsiBlockDeviceConfig(cswRetryDelayMs = 0)).use { dev ->
                dev.init()
                repeat(phase) { pipe.bulkInOverrides.addLast { _, _, _ -> null } }
                pipe.bulkInOverrides.addLast { _, _, n -> assertEquals(13, n); count }
                // Keep the valid status pending. It must never replace an invalid length.
                var retried = false
                pipe.bulkInOverrides.addLast { _, _, _ -> retried = true; null }
                val error = assertThrows("phase $phase count $count", WriteUncertainException::class.java) {
                    dev.writeVerifiedBatch(1, ByteArray(512) { 1 }, 0, 512)
                }
                assertFalse(retried)
                assertEquals(1L, error.lba)
                assertEquals(1, pipe.commands.count { it.opcode == Scsi.WRITE_10 })
                assertEquals(listOf(512), pipe.outChunkSizes)
                assertTrue(dev.isFaulted)
                assertThrows(TransportFaultedException::class.java) { dev.writeBlocks(1, ByteArray(512)) }
            }
        }
    }

    @Test fun partialStatusOnAnIndependentReadInvalidatesTheWholeOutput() {
        for (count in invalid) {
            val pipe = FakeUsbStoragePipe()
            ScsiBlockDevice(pipe, ScsiBlockDeviceConfig(cswRetryDelayMs = 0)).use { dev ->
                dev.init()
                pipe.setBlock(1, ByteArray(512) { 31 })
                pipe.bulkInOverrides.addLast { _, _, _ -> null }
                pipe.bulkInOverrides.addLast { _, _, _ -> count }
                val target = ByteArray(514) { 9 }
                assertThrows(IOException::class.java) { dev.readForVerification(1, target, 1, 512) }
                assertArrayEquals(ByteArray(514) { if (it == 0 || it == 513) 9 else 0 }, target)
            }
        }
    }
}
