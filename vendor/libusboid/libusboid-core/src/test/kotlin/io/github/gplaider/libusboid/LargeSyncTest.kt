package io.github.gplaider.libusboid

import org.junit.Assert.*
import org.junit.Test

class LargeSyncTest {
    private val high = 0x100000010L
    private fun target(response: Int = 0x70, asc: Int = 0x20, residue: Long = 0): FakeUsbStoragePipe {
        val disk = FakeUsbStoragePipe(lastBlockAddress = high + 8)
        val sense = ByteArray(18)
        sense[0] = response.toByte()
        if (response == 0x72 || response == 0x73) {
            sense[1] = 5
            sense[2] = asc.toByte()
        } else {
            sense[2] = 5
            sense[7] = 10
            sense[12] = asc.toByte()
        }
        disk.customCommandHandler = {
            if (it.opcode == Scsi.SYNCHRONIZE_CACHE_16)
                FakeUsbStoragePipe.CustomResponse(1, residue = residue, sense = sense)
            else null
        }
        return disk
    }

    @Test fun remembersSuccessfulFallbackWithoutChangingLargeBlockAddressing() {
        for (format in listOf(0x70,0x72)) {
            val disk = target(format)
            ScsiBlockDevice(disk).use { dev ->
                dev.init()
                dev.writeVerified(high, ByteArray(512) { 1 })
                dev.flush()
                dev.writeVerified(high+1, ByteArray(512) { 2 })
                assertEquals(1, disk.commands.count { it.opcode == Scsi.SYNCHRONIZE_CACHE_16 })
                val syncs = disk.commands.filter { it.opcode == Scsi.SYNCHRONIZE_CACHE_10 }
                assertEquals(3, syncs.size)
                assertTrue(syncs.all { cmd -> cmd.cdb.drop(1).all { it == 0.toByte() } })
                assertEquals(2, disk.commands.count { it.opcode == Scsi.WRITE_16 })
                assertEquals(2, disk.commands.count { it.opcode == Scsi.READ_16 })
                assertEquals(setOf(high,high+1), disk.blocks.keys)
            }
        }
    }

    @Test fun rejectsUnrelatedOrDeferredSenseAndInvalidResidue() {
        for (disk in listOf(target(0x71),target(0x73),target(asc=0x24),target(residue=1),
            FakeUsbStoragePipe(lastBlockAddress = high).apply { failSyncCacheMediumError = true })) {
            ScsiBlockDevice(disk).use { dev ->
                dev.init()
                assertThrows(WriteUncertainException::class.java) { dev.writeVerified(high, ByteArray(512)) }
                assertTrue(dev.isFaulted)
                assertEquals(0, disk.commands.count { it.opcode == Scsi.SYNCHRONIZE_CACHE_10 })
                assertEquals(1, disk.commands.count { it.opcode == Scsi.WRITE_16 })
            }
        }
    }

    @Test fun bothUnsupportedLeavesVerifiedWriteUncertain() {
        val disk = target().apply { unsupportedSyncCache = true }
        ScsiBlockDevice(disk).use { dev ->
            dev.init()
            assertThrows(WriteUncertainException::class.java) { dev.writeVerified(high, ByteArray(512)) }
            assertTrue(dev.isFaulted)
            assertEquals(1, disk.commands.count { it.opcode == Scsi.SYNCHRONIZE_CACHE_10 })
            assertEquals(1, disk.commands.count { it.opcode == Scsi.WRITE_16 })
            assertEquals(0, disk.commands.count { it.opcode == Scsi.READ_16 })
        }
    }
}
