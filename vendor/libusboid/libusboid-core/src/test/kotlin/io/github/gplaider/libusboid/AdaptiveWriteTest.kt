package io.github.gplaider.libusboid

import org.junit.Assert.*
import org.junit.Test

class AdaptiveWriteTest {
    private fun AdaptiveWriteWindow.sample(ns: Long) {
        repeat(5) { completed(commandBytes, ns) }
    }

    @Test fun repeatedCliffsDelayProbesAndRecoveryClearsPenalty() {
        val p = AdaptiveWriteWindow(512, 65536)
        p.sample(120_000)
        p.sample(160_000)
        for (wait in listOf(128, 256, 512, 512)) {
            repeat(2) { p.completed(65536, 4_000_000) }
            repeat(wait) { p.sample(160_000) }
            assertEquals(16384, p.requestBytes)
            p.sample(160_000)
            assertEquals(65536, p.requestBytes)
        }
        p.sample(350_000)
        p.sample(2_000_000)
        repeat(5) { p.sample(160_000) }
        assertEquals(65536, p.requestBytes)
    }

    @Test fun singleOutlierDoesNotRejectFastTrial() {
        val p = AdaptiveWriteWindow(512, 65536)
        p.sample(120_000)
        p.completed(16384, 3_000_000)
        repeat(4) { p.completed(16384, 160_000) }
        assertEquals(65536, p.requestBytes)
    }

    @Test fun slowBusStaysConservative() {
        val p = AdaptiveWriteWindow(512, 65536)
        repeat(40) { p.completed(4096, 6_000_000) }
        assertEquals(4096, p.requestBytes)
    }

    @Test fun fastBusThenSlowdownAndRecovery() {
        val p = AdaptiveWriteWindow(512, 65536)
        p.sample(300_000)
        assertEquals(16384, p.requestBytes)
        p.sample(400_000)
        assertEquals(65536, p.requestBytes)
        p.sample(700_000)
        assertEquals(65536, p.requestBytes)
        p.sample(3_000_000)
        assertEquals(16384, p.requestBytes)
        repeat(4) { p.sample(400_000) }
        assertEquals(16384, p.requestBytes)
        p.sample(400_000)
        assertEquals(65536, p.requestBytes)
        p.completed(512, 100_000_000)
        assertEquals(16384, p.requestBytes)
    }

    @Test fun failedSpeedTrialBacksOffAndIgnoresShortTails() {
        val p = AdaptiveWriteWindow(512, 65536)
        p.sample(100_000)
        repeat(20) { p.completed(512, 1) }
        assertEquals(16384, p.requestBytes)
        p.sample(400_000)
        assertEquals(4096, p.requestBytes)
    }

    @Test fun legacyPlatformCapsRequestsEvenForLargeSectors() {
        val p = AdaptiveWriteWindow(65536, 16384)
        p.sample(800_000)
        repeat(10) { p.sample(300_000) }
        assertEquals(16384, p.requestBytes)
        assertEquals(65536, p.commandBytes)
    }

    @Test fun writesOnlyCallerRangeAndKeepsFixedPathIndependent() {
        val p = FakeUsbStoragePipe(lastBlockAddress = 4095)
        val d = ScsiBlockDevice(p).apply { init() }
        val bytes = ByteArray(1048576 + 4) { (it * 17).toByte() }
        d.writeAdaptiveVerified(8, bytes, 2, 1048576)
        assertEquals((8L until 2056L).toSet(), p.blocks.keys)
        assertEquals(1048576, p.commands.filter { it.opcode == Scsi.WRITE_10 }.sumOf { it.dataLength })
        assertEquals(1, p.flushCount)
        assertEquals(0L, d.positionBytes)
        p.outChunkSizes.clear()
        d.writeBlocks(0, ByteArray(8192))
        assertEquals(listOf(4096,4096), p.outChunkSizes)
        assertEquals(4096, ScsiBlockDevice(FakeUsbStoragePipe()).adaptiveOutBytes)
    }

    @Test fun verifiedReadbackHonorsSmallCommandLimitAndPartialFinalChunk() {
        val pipe = FakeUsbStoragePipe()
        val config = ScsiBlockDeviceConfig(maxReadBlocksPerCommand = 3)
        ScsiBlockDevice(pipe, config).use { device ->
            device.init()
            val data = ByteArray(8 * 512 + 5) { (it / 512 + it).toByte() }
            device.writeAdaptiveVerified(21, data, 5, 8 * 512)
            val reads = pipe.commands.filter { it.opcode == Scsi.READ_10 }
            assertEquals(listOf(1536, 1536, 1024), reads.map { it.dataLength })
            assertEquals(1, pipe.flushCount)
        }
    }

    @Test fun corruptionAtLastByteOfPartialReadbackFaultsSession() {
        val pipe = FakeUsbStoragePipe()
        ScsiBlockDevice(pipe, ScsiBlockDeviceConfig(maxReadBlocksPerCommand = 3)).use { device ->
            device.init()
            pipe.customCommandHandler = { command ->
                if (command.opcode == Scsi.READ_10) pipe.blocks.getValue(28L)[511] = 42
                null
            }
            val error = assertThrows(WriteUncertainException::class.java) {
                device.writeAdaptiveVerified(21, ByteArray(8 * 512 + 7), 5, 8 * 512)
            }
            assertTrue(error.cause!!.message!!.contains("LBA 28"))
            assertTrue(device.isFaulted)
        }
    }

    @Test fun lostStatusNeverReplaysOrDownshiftsAndRetries() {
        val p = FakeUsbStoragePipe()
        val d = ScsiBlockDevice(p,ScsiBlockDeviceConfig(cswRetryDelayMs=0)).apply { init() }
        repeat(2) { p.bulkInOverrides.addLast { _,_,_ -> -1 } }
        assertThrows(WriteUncertainException::class.java) { d.writeAdaptiveVerified(0, ByteArray(131072)) }
        assertEquals(1,p.commands.count { it.opcode == Scsi.WRITE_10 })
        assertThrows(TransportFaultedException::class.java) { d.writeAdaptiveVerified(0, ByteArray(512)) }
    }

    @Test fun noOverridesOfExplicitPolicy() {
        val p = FakeUsbStoragePipe()
        val d = ScsiBlockDevice(p,ScsiBlockDeviceConfig(maxOutChunkBytes=2048)).apply { init() }
        assertThrows(IllegalArgumentException::class.java) { d.writeAdaptiveVerified(0,ByteArray(512)) }
        assertTrue(p.blocks.isEmpty())
    }
}
