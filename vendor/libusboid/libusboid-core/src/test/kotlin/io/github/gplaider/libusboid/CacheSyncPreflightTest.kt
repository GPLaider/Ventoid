package io.github.gplaider.libusboid

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class CacheSyncPreflightTest {
    private fun open(pipe: FakeUsbStoragePipe) =
        ScsiBlockDevice(pipe, ScsiBlockDeviceConfig(cswRetryDelayMs = 0)).apply { init() }

    private fun FakeUsbStoragePipe.writes() =
        commands.filter { it.opcode == Scsi.WRITE_10 || it.opcode == Scsi.WRITE_16 }

    private fun FakeUsbStoragePipe.syncs() =
        commands.filter { it.opcode == Scsi.SYNCHRONIZE_CACHE_10 || it.opcode == Scsi.SYNCHRONIZE_CACHE_16 }

    private fun fixedInvalidOpcodeSense(): ByteArray = ByteArray(18).apply {
        this[0] = 0x70
        this[2] = 5
        this[7] = 10
        this[12] = 0x20
    }

    @Test fun supportedDrivePassesBeforeAnyWrite() {
        val pipe = FakeUsbStoragePipe()
        open(pipe).use { disk ->
            disk.requireCacheSyncSupported()
            assertEquals(1, pipe.flushCount)
            assertEquals(listOf(Scsi.SYNCHRONIZE_CACHE_10), pipe.syncs().map { it.opcode })
            assertTrue(pipe.writes().isEmpty())
            assertTrue(pipe.blocks.isEmpty())

            disk.writeVerifiedBatch(0, ByteArray(512) { 1 }, 0, 512)
            assertTrue(pipe.getBlock(0).all { it == 1.toByte() })
        }
    }

    @Test fun unsupportedSyncRejectsBeforeAnyWrite() {
        val pipe = FakeUsbStoragePipe().apply { unsupportedSyncCache = true }
        open(pipe).use { disk ->
            assertThrows(CacheSyncUnsupportedException::class.java) { disk.requireCacheSyncSupported() }
            assertEquals(1, pipe.flushCount)
            assertTrue(pipe.writes().isEmpty())
            assertTrue(pipe.blocks.isEmpty())
            assertFalse(disk.isFaulted)
        }
    }

    @Test fun mediumErrorDuringSyncRejectsBeforeAnyWrite() {
        val pipe = FakeUsbStoragePipe().apply { failSyncCacheMediumError = true }
        open(pipe).use { disk ->
            assertThrows(CacheSyncUnsupportedException::class.java) { disk.requireCacheSyncSupported() }
            assertTrue(pipe.writes().isEmpty())
            assertTrue(pipe.blocks.isEmpty())
        }
    }

    @Test fun largeDriveFallsBackToSync10OnInvalidOpcode() {
        val high = 0x1_0000_0000L
        val pipe = FakeUsbStoragePipe(lastBlockAddress = high + 8)
        val sense = fixedInvalidOpcodeSense()
        pipe.customCommandHandler = { cmd ->
            if (cmd.opcode == Scsi.SYNCHRONIZE_CACHE_16) {
                FakeUsbStoragePipe.CustomResponse(1, sense = sense)
            } else {
                null
            }
        }
        open(pipe).use { disk ->
            disk.requireCacheSyncSupported()
            assertEquals(
                listOf(Scsi.SYNCHRONIZE_CACHE_16, Scsi.SYNCHRONIZE_CACHE_10),
                pipe.syncs().map { it.opcode },
            )
            assertTrue(pipe.writes().isEmpty())
            assertTrue(pipe.blocks.isEmpty())
        }
    }

    @Test fun largeDriveRejectingBothSyncCommandsThrows() {
        val high = 0x1_0000_0000L
        val pipe = FakeUsbStoragePipe(lastBlockAddress = high + 8).apply { unsupportedSyncCache = true }
        val sense = fixedInvalidOpcodeSense()
        pipe.customCommandHandler = { cmd ->
            if (cmd.opcode == Scsi.SYNCHRONIZE_CACHE_16) {
                FakeUsbStoragePipe.CustomResponse(1, sense = sense)
            } else {
                null
            }
        }
        open(pipe).use { disk ->
            assertThrows(CacheSyncUnsupportedException::class.java) { disk.requireCacheSyncSupported() }
            assertEquals(
                listOf(Scsi.SYNCHRONIZE_CACHE_16, Scsi.SYNCHRONIZE_CACHE_10),
                pipe.syncs().map { it.opcode },
            )
            assertTrue(pipe.writes().isEmpty())
            assertTrue(pipe.blocks.isEmpty())
        }
    }
}
