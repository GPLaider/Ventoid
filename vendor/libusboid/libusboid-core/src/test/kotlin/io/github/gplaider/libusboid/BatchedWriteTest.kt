package io.github.gplaider.libusboid

import org.junit.Assert.*
import org.junit.Test

class BatchedWriteTest {
    @Test fun probesOnceThenGroupsAtTheSupportedSize() {
        for (cap in listOf(4096, 16384, 65536)) {
            val p = AdaptiveWriteWindow(512, cap, true)
            p.completed(512, 1)
            assertEquals(4096, p.requestBytes)
            p.completed(4096, 120_000)
            if (cap > 4096) {
                assertEquals(16384, p.commandBytes)
                p.completed(16384, 160_000)
                if (cap > 16384) {
                    assertEquals(65536, p.commandBytes)
                    p.completed(65536, 240_000)
                }
                assertEquals(262144, p.commandBytes)
            }
            assertEquals(cap, p.requestBytes)
        }
    }

    @Test fun cliffFallsBackAfterOneProbeThenRecovers() {
        val p = AdaptiveWriteWindow(512, 65536, true)
        p.completed(4096, 120_000)
        p.completed(16384, 160_000)
        p.completed(65536, 4_000_000)
        assertEquals(16384, p.commandBytes)
        p.completed(16384, 160_000)
        repeat(40) {
            assertEquals(16384, p.requestBytes)
            assertEquals(262144, p.commandBytes)
            p.completed(262144, 1_000_000)
        }
        repeat(5) { p.completed(262144, 1_000_000) }
        assertEquals(65536, p.commandBytes)
        p.completed(65536, 180_000)
        assertEquals(262144, p.commandBytes)
        repeat(2) { p.completed(262144, 12_000_000) }
        assertEquals(16384, p.requestBytes)
    }

    @Test fun largeLogicalBlocksNeverExceedPipeLimit() {
        for (sector in listOf(512,4096,65536)) {
            val disk = FakeUsbStoragePipe(lastBlockAddress = 4095, reportedBlockSize = sector)
            val pipe = object : UsbBulkPipe by disk, BulkWriteLimit {
                override val maxWriteRequestBytes = 16384
            }
            ScsiBlockDevice(pipe).use { device ->
                device.init()
                val size = 1048576 + sector
                val source = ByteArray(size + 9) { (it * 31).toByte() }
                device.writeAdaptiveBatchedVerified(3, source, 7, size)
                assertTrue(disk.outChunkSizes.all { it <= 16384 })
                assertEquals((3L until 3L + size / sector).toSet(), disk.blocks.keys)
                assertEquals(4096, device.adaptiveOutBytes)
                assertEquals(0L, device.positionBytes)
                assertEquals(1, disk.flushCount)
            }
        }
    }

    @Test fun partialOutFaultsWithoutReplay() {
        val disk = FakeUsbStoragePipe()
        ScsiBlockDevice(disk).use { device ->
            device.init()
            disk.bulkOutOverrides.addLast { _,_,_ -> null }
            disk.bulkOutOverrides.addLast { _,_,_ -> 512 }
            val error = assertThrows(WriteUncertainException::class.java) {
                device.writeAdaptiveBatchedVerified(5, ByteArray(262144))
            }
            assertEquals(5L, error.lba)
            assertEquals(8, error.blocks)
            assertEquals(1, disk.commands.count { it.opcode == Scsi.WRITE_10 })
            assertThrows(TransportFaultedException::class.java) {
                device.writeAdaptiveBatchedVerified(5, ByteArray(512))
            }
        }
    }

    // Seed a calibrated session without depending on the test runner's wall clock.
    private fun seedBatch(device: ScsiBlockDevice) {
        val window = AdaptiveWriteWindow(512, 65536, true)
        window.completed(4096, 120_000)
        window.completed(16384, 160_000)
        window.completed(65536, 240_000)
        ScsiBlockDevice::class.java.getDeclaredField("batchWindow").apply {
            isAccessible = true
            set(device, window)
        }
    }

    @Test fun faultsInsideGroupedWriteAndAfterCommitNeverReplay() {
        for (failure in 0..4) {
            val disk = FakeUsbStoragePipe(lastBlockAddress = 4095)
            ScsiBlockDevice(disk, ScsiBlockDeviceConfig(cswRetryDelayMs = 0)).use { device ->
                device.init()
                seedBatch(device)
                if (failure == 4) {
                    repeat(2) { disk.bulkInOverrides.addLast { _,_,_ -> -1 } }
                } else {
                    repeat(1 + failure) { disk.bulkOutOverrides.addLast { _,_,_ -> null } }
                    disk.bulkOutOverrides.addLast { _,_,n -> n / 2 }
                }
                val error = assertThrows(WriteUncertainException::class.java) {
                    device.writeAdaptiveBatchedVerified(11, ByteArray(524288))
                }
                assertEquals(11L, error.lba)
                assertEquals(512, error.blocks)
                assertEquals(List(failure) { 65536 }, disk.outChunkSizes)
                assertEquals(if (failure == 4) 512 else 0, disk.blocks.size)
                assertEquals(0, disk.flushCount)
                assertThrows(TransportFaultedException::class.java) {
                    device.writeBlocks(11, ByteArray(512))
                }
                assertEquals(1, disk.commands.count { it.opcode == Scsi.WRITE_10 })
            }
        }
    }

    @Test fun seededRandomSlicesCrossCommandBoundaries() {
        val random = kotlin.random.Random(731)
        for (sector in listOf(512, 4096, 65536)) {
            val disk = FakeUsbStoragePipe(lastBlockAddress = 8191, reportedBlockSize = sector)
            ScsiBlockDevice(disk).use { device ->
                device.init()
                repeat(24) {
                    val count = 262144 / sector + random.nextInt(-3, 6)
                    val start = random.nextLong(1, 1024)
                    val offset = random.nextInt(1, 33)
                    val length = count * sector
                    val data = random.nextBytes(offset + length + 17)
                    disk.blocks.clear()
                    seedBatch(device)
                    device.writeAdaptiveBatchedVerified(start, data, offset, length)
                    assertEquals(count, disk.blocks.size)
                    repeat(count) { j ->
                        val pos = offset + sector * j
                        assertArrayEquals(data.copyOfRange(pos, pos + sector), disk.blocks[start + j])
                    }
                }
                assertEquals(24, disk.flushCount)
            }
        }
    }

    @Test fun customWriteLimitsAreNeverReplaced() {
        val disk = FakeUsbStoragePipe()
        ScsiBlockDevice(disk, ScsiBlockDeviceConfig(maxWriteBlocksPerCommand = 2)).use {
            it.init()
            assertThrows(IllegalArgumentException::class.java) {
                it.writeAdaptiveBatchedVerified(0, ByteArray(4096))
            }
            assertTrue(disk.blocks.isEmpty())
        }
    }
}
