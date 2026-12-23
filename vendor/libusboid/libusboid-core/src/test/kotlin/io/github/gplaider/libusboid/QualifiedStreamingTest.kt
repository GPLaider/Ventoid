package io.github.gplaider.libusboid

import java.io.ByteArrayInputStream
import org.junit.Assert.*
import org.junit.Test

class QualifiedStreamingTest {
    private class Target(
        override val maxWriteRequestBytes: Int = 1048576,
        override val maxReadRequestBytes: Int = 1048576,
        val fake: FakeUsbStoragePipe = FakeUsbStoragePipe(lastBlockAddress = 16383),
    ) : UsbBulkPipe by fake, BulkWriteLimit, BulkReadLimit {
        val reads = mutableListOf<Int>()
        var truncate = false
        override fun bulkIn(buffer: ByteArray, offset: Int, length: Int, timeoutMs: Int): Int {
            if (length >= 512) reads += length
            val n = fake.bulkIn(buffer, offset, length, timeoutMs)
            return if (truncate && length > 131072) n - 1 else n
        }
    }

    @Test fun requiresExplicitBidirectionalLimits() {
        for (pipe in listOf(Target(65536), Target(maxReadRequestBytes = 131072), FakeUsbStoragePipe())) {
            ScsiBlockDevice(pipe).use { dev ->
                dev.init()
                assertThrows(IllegalArgumentException::class.java) { dev.enableQualifiedStreaming(262144) }
            }
        }
        ScsiBlockDevice(Target()).use { dev ->
            dev.init()
            assertThrows(IllegalArgumentException::class.java) { dev.enableQualifiedStreaming(524288) }
            dev.enableAdaptiveReadback()
            assertThrows(IllegalStateException::class.java) { dev.enableQualifiedStreaming(1048576) }
        }
    }

    @Test fun optInOnlyAffectsStreaming() {
        for (limit in listOf(262144,1048576)) {
            val pipe = Target()
            ScsiBlockDevice(pipe).use { dev ->
                dev.init()
                dev.enableQualifiedStreaming(limit)
                assertThrows(IllegalStateException::class.java) { dev.enableAdaptiveReadback() }
                val source = ByteArray(2097152 + 512) { (it * 17).toByte() }
                val progress = mutableListOf<Long>()
                dev.writeVerifiedFrom(ByteArrayInputStream(source), 9, source.size / 512L) { progress += it }
                assertEquals(listOf(2097152L, source.size.toLong()), progress)
                assertEquals(2, pipe.fake.flushCount)
                assertTrue(pipe.fake.outChunkSizes.all { it <= limit })
                assertTrue(pipe.fake.commands.all { it.dataLength <= limit })
                assertEquals(List(2097152 / limit) { limit } + 512, pipe.reads)
                assertEquals(4096, dev.adaptiveBatchOutBytes)
                assertEquals(16384, dev.readChunkBytes)
                pipe.reads.clear()
                pipe.fake.outChunkSizes.clear()
                dev.writeVerified(0, ByteArray(65536))
                assertEquals(List(4) { 16384 }, pipe.reads)
                assertEquals(List(16) { 4096 }, pipe.fake.outChunkSizes)
            }
        }
    }

    @Test fun fastAndCliffPolicy() {
        val p = AdaptiveWriteWindow(512, 1048576, true, true)
        for (n in listOf(16384,65536,262144,1048576)) {
            assertEquals(n, p.requestBytes)
            p.completed(n, 100000L + n)
        }
        assertEquals(1048576, p.commandBytes)
        val slow = AdaptiveWriteWindow(512, 1048576, true, true)
        slow.completed(16384, 100000)
        slow.completed(65536, 4000000)
        assertEquals(16384, slow.requestBytes)
        slow.completed(16384, 100000)
        assertEquals(262144, slow.commandBytes)
    }

    @Test fun lostStatusAtLargestSizeLatchesWholeCommandWithoutReplay() {
        val pipe = Target()
        ScsiBlockDevice(pipe, ScsiBlockDeviceConfig(cswRetryDelayMs = 0)).use { dev ->
            dev.init()
            dev.enableQualifiedStreaming(1048576)
            // Seed the live policy to avoid timing dependencies in this failure test.
            val field = ScsiBlockDevice::class.java.getDeclaredField("streamWindow")
            field.isAccessible = true
            val window = field.get(dev) as AdaptiveWriteWindow
            for (n in listOf(16384, 65536, 262144)) window.completed(n, 100000L + n)
            assertEquals(1048576, dev.streamOutBytes)
            repeat(2) { pipe.fake.bulkInOverrides.addLast { _,_,_ -> -1 } }
            val e = assertThrows(WriteUncertainException::class.java) {
                dev.writeVerifiedFrom(ByteArrayInputStream(ByteArray(2097152)), 17, 4096) { fail() }
            }
            assertEquals(17L, e.lba)
            assertEquals(2048, e.blocks)
            assertEquals(listOf(1048576), pipe.fake.outChunkSizes)
            assertEquals(2048, pipe.fake.blocks.size)
            assertEquals(0, pipe.fake.flushCount)
            assertTrue(dev.isFaulted)
        }
    }

    @Test fun shortReadStopsFurtherSourceConsumption() {
        val pipe = Target()
        ScsiBlockDevice(pipe).use { dev ->
            dev.init()
            dev.enableQualifiedStreaming(1048576)
            pipe.truncate = true
            val source = ByteArrayInputStream(ByteArray(2097152 + 512))
            val e = assertThrows(WriteUncertainException::class.java) {
                dev.writeVerifiedFrom(source, 19, 4097) { fail("Unverified progress") }
            }
            assertEquals(19L, e.lba)
            assertEquals(4096, e.blocks)
            assertEquals(512, source.available())
            assertTrue(dev.isFaulted)
        }
    }

    @Test fun groupedBatchesRespectRequestLimitAndTail() {
        for (limit in listOf(262144, 1048576)) {
            val pipe = Target()
            ScsiBlockDevice(pipe, ScsiBlockDeviceConfig(maxReadBlocksPerCommand = 4096)).use { dev ->
                dev.init()
                dev.enableGroupedStreaming(limit)
                assertThrows(IllegalStateException::class.java) { dev.enableQualifiedStreaming(limit) }
                val data = ByteArray(2097152 + 512) { (it * 37).toByte() }
                dev.writeVerifiedBatch(7, data, 13, 2097152)
                dev.writeVerifiedBatch(4103, data, 0, 512)
                assertEquals(0L, dev.positionBytes)
                assertEquals(2, pipe.fake.flushCount)
                assertEquals(List(2097152 / limit) { limit } + 512, pipe.reads)
                assertTrue(pipe.fake.outChunkSizes.all { it <= limit })
                assertArrayEquals(data.copyOfRange(13, 525), pipe.fake.getBlock(7))
                assertArrayEquals(data.copyOfRange(0, 512), pipe.fake.getBlock(4103))
            }
        }
    }

    @Test fun groupedRequiresExplicitCapacityAndRejectsInvalidBatchesBeforeWrite() {
        val pipe = Target()
        ScsiBlockDevice(pipe).use { dev ->
            dev.init()
            assertThrows(IllegalArgumentException::class.java) { dev.enableGroupedStreaming(262144) }
            val data = ByteArray(2097664)
            for (length in listOf(0, 511, data.size)) {
                assertThrows(IllegalArgumentException::class.java) { dev.writeVerifiedBatch(0, data, 0, length) }
            }
            assertTrue(pipe.fake.outChunkSizes.isEmpty())
        }
    }

    @Test fun groupedShortReadLatchesWholeBatch() {
        val pipe = Target()
        ScsiBlockDevice(pipe, ScsiBlockDeviceConfig(maxReadBlocksPerCommand = 4096)).use { dev ->
            dev.init()
            dev.enableGroupedStreaming(262144)
            pipe.truncate = true
            val error = assertThrows(WriteUncertainException::class.java) {
                dev.writeVerifiedBatch(12, ByteArray(2097152), 0, 2097152)
            }
            assertEquals(4096, error.blocks)
            assertEquals(12L, error.lba)
            assertTrue(dev.isFaulted)
            assertThrows(TransportFaultedException::class.java) {
                dev.writeVerifiedBatch(12, ByteArray(512), 0, 512)
            }
            assertEquals(2097152, pipe.fake.outChunkSizes.sum())
        }
    }

    @Test fun secondPassUsesSelectedCapWithoutChangingNormalReadsOrCursor() {
        for (grouped in listOf(false, true)) {
            val target = Target()
            target.fake.setBlock(5L, ByteArray(512) { 73 })
            ScsiBlockDevice(target, ScsiBlockDeviceConfig(maxReadBlocksPerCommand = 4096)).use { dev ->
                dev.init()
                if (grouped) dev.enableGroupedStreaming(262144) else dev.enableQualifiedStreaming(262144)
                dev.seek(512)
                val buffer = ByteArray(2097154) { -1 }
                assertEquals(2097152, dev.readForVerification(5, buffer, 1, 2097152))
                assertEquals(List(8) { 262144 }, target.reads)
                assertEquals(if (grouped) 1 else 8, target.fake.commands.count { it.opcode == Scsi.READ_10 })
                assertEquals(512L, dev.positionBytes)
                assertEquals((-1).toByte(), buffer.first())
                assertEquals((-1).toByte(), buffer.last())
                assertTrue(buffer.sliceArray(1..512).all { it == 73.toByte() })
                target.reads.clear()
                dev.readBlocks(0L, ByteArray(65536))
                assertEquals(List(4) { 16384 }, target.reads)
            }
        }
    }

    @Test fun failedSecondPassClearsEntireDestinationWithoutWriting() {
        val target = Target()
        ScsiBlockDevice(target, ScsiBlockDeviceConfig(maxReadBlocksPerCommand = 4096)).use { dev ->
            dev.init()
            dev.enableGroupedStreaming(1048576)
            target.truncate = true
            val buffer = ByteArray(2097154) { 99 }
            assertThrows(java.io.IOException::class.java) { dev.readForVerification(1, buffer, 1, 2097152) }
            assertTrue((1..2097152).all { buffer[it] == 0.toByte() })
            assertEquals(99.toByte(), buffer.first())
            assertEquals(99.toByte(), buffer.last())
            assertEquals(0L, dev.positionBytes)
            assertTrue(target.fake.outChunkSizes.isEmpty())
        }
    }
}
