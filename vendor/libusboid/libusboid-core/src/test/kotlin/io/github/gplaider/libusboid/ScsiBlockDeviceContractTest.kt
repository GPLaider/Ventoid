package io.github.gplaider.libusboid

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.util.Random

class ScsiBlockDeviceContractTest {
    private fun fastConfig(
        maxReadBlocksPerCommand: Int = 2048,
        maxWriteBlocksPerCommand: Int = 8,
        readyMaxAttempts: Int = 12,
    ) = ScsiBlockDeviceConfig(
        maxReadBlocksPerCommand = maxReadBlocksPerCommand,
        maxWriteBlocksPerCommand = maxWriteBlocksPerCommand,
        readyMaxAttempts = readyMaxAttempts,
        readyRetryDelayMs = 0L,
        cswRetryDelayMs = 0L,
        sleeper = Sleeper { },
    )

    @Test
    fun initClaimFailureClosesPipe() {
        val pipe = FakeUsbStoragePipe().apply { claimInterfaceResult = false }
        val device = ScsiBlockDevice(pipe, fastConfig())
        try {
            device.init()
            fail("Expected IOException")
        } catch (error: IOException) {
            assertTrue(error.message!!.contains("Failed to claim USB interface"))
        }
        assertTrue(pipe.closed)
    }

    @Test
    fun initSetInterfacePolicyAlt0BestEffortVsNonZeroHardFail() {
        val pipeAlt0 = FakeUsbStoragePipe(alternateSetting = 0).apply { setInterfaceResult = false }
        ScsiBlockDevice(pipeAlt0, fastConfig()).use { dev ->
            dev.init()
            assertEquals(1024L, dev.blockCount)
        }

        val pipeAlt1 = FakeUsbStoragePipe(alternateSetting = 1).apply { setInterfaceResult = false }
        val devAlt1 = ScsiBlockDevice(pipeAlt1, fastConfig())
        try {
            devAlt1.init()
            fail("Expected IOException for non-zero alternate setting")
        } catch (error: IOException) {
            assertTrue(error.message!!.contains("alternateSetting=1"))
        }
        assertTrue(pipeAlt1.released)
        assertTrue(pipeAlt1.closed)
    }

    @Test
    fun initRetriesTestUnitReadyUntilReady() {
        val pipe = FakeUsbStoragePipe().apply { turFailCount = 3 }
        ScsiBlockDevice(pipe, fastConfig()).use { dev ->
            dev.init()
            val turCount = pipe.commands.count { it.opcode == Scsi.TEST_UNIT_READY }
            assertEquals(4, turCount)
        }
    }

    @Test
    fun initRejectsInvalidBlockSizeAndClosesPipe() {
        val pipe = FakeUsbStoragePipe(reportedBlockSize = 500)
        val dev = ScsiBlockDevice(pipe, fastConfig())
        try {
            dev.init()
            fail("Expected IOException")
        } catch (error: IOException) {
            assertTrue(error.message!!.contains("Unsupported SCSI block size"))
        }
        assertTrue(pipe.closed)
    }

    @Test
    fun capacityBoundary0x7fffffffAnd0x80000000UseUnsignedReadCapacity10() {
        // 0x7fffffff: last LBA fits in signed 32-bit; blockCount = 0x80000000.
        val pipe1 = FakeUsbStoragePipe(lastBlockAddress = 0x7fff_ffffL)
        ScsiBlockDevice(pipe1, fastConfig()).use { dev ->
            dev.init()
            assertEquals(0x8000_0000L, dev.blockCount)
            assertEquals(0x8000_0000L * 512L, dev.sizeBytes)
            assertFalse(pipe1.commands.any { it.opcode == Scsi.SERVICE_ACTION_IN_16 })

            val payload = ByteArray(512) { 0x42 }
            dev.writeBlocks(0x7fff_ffffL, payload)
            val readBack = ByteArray(512)
            dev.readBlocks(0x7fff_ffffL, readBack)
            assertArrayEquals(payload, readBack)
            assertTrue(pipe1.commands.any { it.opcode == Scsi.WRITE_10 })
            assertTrue(pipe1.commands.any { it.opcode == Scsi.READ_10 })
        }

        // 0x80000000: unsigned 32-bit high bit set; still READ CAPACITY(10) and READ/WRITE(10).
        val pipe2 = FakeUsbStoragePipe(lastBlockAddress = 0x8000_0000L)
        ScsiBlockDevice(pipe2, fastConfig()).use { dev ->
            dev.init()
            assertEquals(0x8000_0001L, dev.blockCount)
            assertFalse(pipe2.commands.any { it.opcode == Scsi.SERVICE_ACTION_IN_16 })

            val payload = ByteArray(512) { 0x61 }
            dev.writeBlocks(0x8000_0000L, payload)
            val readBack = ByteArray(512)
            dev.readBlocks(0x8000_0000L, readBack)
            assertArrayEquals(payload, readBack)
            assertTrue(pipe2.commands.any { it.opcode == Scsi.WRITE_10 })
            assertTrue(pipe2.commands.any { it.opcode == Scsi.READ_10 })
        }
    }

    @Test
    fun capacityBoundary0xffffffffAndBeyondSwitchesTo16ByteScsiCommands() {
        val highLba = 0x1_0000_0010L
        val pipe = FakeUsbStoragePipe(lastBlockAddress = highLba)
        ScsiBlockDevice(pipe, fastConfig()).use { dev ->
            dev.init()
            assertEquals(highLba + 1L, dev.blockCount)
            assertTrue(pipe.commands.any { it.opcode == Scsi.SERVICE_ACTION_IN_16 })

            val payload = ByteArray(1024) { ((it * 7) and 0xff).toByte() }
            dev.writeBlocks(highLba - 1L, payload)
            val readBack = ByteArray(1024)
            dev.readBlocks(highLba - 1L, readBack)
            dev.flush()

            assertArrayEquals(payload, readBack)
            assertTrue(pipe.commands.any { it.opcode == Scsi.WRITE_16 })
            assertTrue(pipe.commands.any { it.opcode == Scsi.READ_16 })
            assertTrue(pipe.commands.any { it.opcode == Scsi.SYNCHRONIZE_CACHE_16 })
        }
    }

    @Test
    fun readSupportsNonZeroOffsetAndChunkingWithoutTouchingNeighborBytes() {
        val pipe = FakeUsbStoragePipe(lastBlockAddress = 63L)
        for (lba in 0L until 6L) {
            pipe.setBlock(lba, ByteArray(512) { ((lba * 31 + it) and 0xff).toByte() })
        }

        ScsiBlockDevice(pipe, fastConfig(maxReadBlocksPerCommand = 2)).use { dev ->
            dev.init()
            val sentinel = 0xEE.toByte()
            val target = ByteArray(16 + 6 * 512 + 16) { sentinel }

            dev.seek(0L)
            val read = dev.read(target, offset = 16, length = 6 * 512)
            assertEquals(6 * 512, read)
            assertEquals(6L * 512L, dev.positionBytes)

            // Guard bands must be untouched.
            for (i in 0 until 16) assertEquals(sentinel, target[i])
            for (i in target.size - 16 until target.size) assertEquals(sentinel, target[i])

            for (lba in 0L until 6L) {
                val expected = pipe.getBlock(lba)
                val actual = target.copyOfRange(16 + lba.toInt() * 512, 16 + (lba.toInt() + 1) * 512)
                assertArrayEquals(expected, actual)
            }
            // 6 blocks with maxReadBlocksPerCommand=2 => 3 READ commands.
            assertEquals(3, pipe.commands.count { it.opcode == Scsi.READ_10 })
        }
    }

    @Test
    fun outOfRangeReadOrWriteFailsBeforeSendingCbw() {
        val pipe = FakeUsbStoragePipe(lastBlockAddress = 7L)
        ScsiBlockDevice(pipe, fastConfig()).use { dev ->
            dev.init()
            val countBefore = pipe.commands.size

            try {
                dev.readBlocks(7L, ByteArray(1024))
                fail("Expected IOException")
            } catch (_: IOException) {
            }
            try {
                dev.writeBlocks(8L, ByteArray(512))
                fail("Expected IOException")
            } catch (_: IOException) {
            }

            assertEquals(countBefore, pipe.commands.size)
        }
    }

    @Test
    fun lostCswOnWriteThrowsWriteUncertainNeverReplaysAndLatchesHandle() {
        val pipe = FakeUsbStoragePipe(lastBlockAddress = 63L)
        ScsiBlockDevice(pipe, fastConfig(maxWriteBlocksPerCommand = 4)).use { dev ->
            dev.init()

            // Allow chunk 1 (LBA 0..3) to complete normally, then drop BOTH CSW attempts on chunk 2 (LBA 4..7).
            val data = ByteArray(8 * 512) { ((it * 13) and 0xff).toByte() }
            // Chunk 1: CBW + DATA_OUT + 1 bulkIn(CSW). Chunk 2: CBW + DATA_OUT + 2 failed bulkIn(CSW).
            pipe.bulkInOverrides.addLast { _, _, _ -> null } // Chunk 1 CSW succeeds
            pipe.bulkInOverrides.addLast { _, _, _ -> -1 }   // Chunk 2 CSW attempt 1 fails
            pipe.bulkInOverrides.addLast { _, _, _ -> -1 }   // Chunk 2 CSW retry fails

            dev.seek(0L)
            try {
                dev.write(data)
                fail("Expected WriteUncertainException")
            } catch (uncertain: WriteUncertainException) {
                assertEquals(4L * 512L, uncertain.byteOffset)
                assertEquals(4L, uncertain.lba)
                assertEquals(4, uncertain.blocks)
                assertTrue(uncertain.message!!.contains("Completion is unknown"))
            }

            // Must have issued exactly 2 WRITE(10) commands (chunk 1 + chunk 2 once, ZERO replay of chunk 2).
            assertEquals(2, pipe.commands.count { it.opcode == Scsi.WRITE_10 })
            assertTrue(dev.isFaulted)

            // All subsequent I/O on this handle must be blocked until closed and reopened.
            try {
                dev.readBlocks(0L, ByteArray(512))
                fail("Expected TransportFaultedException")
            } catch (_: TransportFaultedException) {
            }
            try {
                dev.writeBlocks(0L, ByteArray(512))
                fail("Expected TransportFaultedException")
            } catch (_: TransportFaultedException) {
            }
            try {
                dev.flush()
                fail("Expected TransportFaultedException")
            } catch (_: TransportFaultedException) {
            }
            try {
                dev.execute(Scsi.inquiry(36), ByteArray(36), 36, dataIn = true)
                fail("Expected TransportFaultedException")
            } catch (_: TransportFaultedException) {
            }
        }

        // Reopening on a fresh handle allows independent media verification.
        pipe.closed = false
        ScsiBlockDevice(pipe, fastConfig()).use { reopened ->
            reopened.init()
            val verify = ByteArray(512)
            reopened.readBlocks(4L, verify)
            // Note: DATA OUT had actually reached the device before CSW dropped!
            val expectedBlock4 = ByteArray(512) { (((4 * 512 + it) * 13) and 0xff).toByte() }
            assertArrayEquals(expectedBlock4, verify)
        }
    }

    @Test
    fun flushIgnoresUnsupportedSynchronizeCacheButFailsOnMediumError() {
        val pipeUnsupported = FakeUsbStoragePipe().apply { unsupportedSyncCache = true }
        ScsiBlockDevice(pipeUnsupported, fastConfig()).use { dev ->
            dev.init()
            dev.flush() // Must not throw.
            assertEquals(1, pipeUnsupported.flushCount)
        }

        val pipeMediumErr = FakeUsbStoragePipe().apply { failSyncCacheMediumError = true }
        ScsiBlockDevice(pipeMediumErr, fastConfig()).use { dev ->
            dev.init()
            try {
                dev.flush()
                fail("Expected IOException")
            } catch (error: IOException) {
                assertTrue(error.message!!.contains("USB final cache sync failed"))
            }
        }
    }

    @Test
    fun seededRandomizedWriteFlushReadbackConsistencyAcross512And4096ByteDisks() {
        val rng = Random(20261213L)
        for (blockSize in listOf(512, 4096)) {
            val totalBlocks = 128
            val pipe = FakeUsbStoragePipe(
                lastBlockAddress = (totalBlocks - 1).toLong(),
                reportedBlockSize = blockSize,
            )
            val shadow = ByteArray(totalBlocks * blockSize)

            ScsiBlockDevice(
                pipe,
                fastConfig(maxReadBlocksPerCommand = 16, maxWriteBlocksPerCommand = 6),
            ).use { dev ->
                dev.init()
                assertEquals(blockSize, dev.blockSize)
                assertEquals(totalBlocks.toLong(), dev.blockCount)

                repeat(250) { round ->
                    val lba = rng.nextInt(totalBlocks)
                    val blocks = 1 + rng.nextInt(minOf(12, totalBlocks - lba))
                    val len = blocks * blockSize
                    val padBefore = rng.nextInt(32)
                    val padAfter = rng.nextInt(32)
                    val writeBuf = ByteArray(padBefore + len + padAfter)
                    rng.nextBytes(writeBuf)

                    if (round % 2 == 0) {
                        dev.writeBlocks(lba.toLong(), writeBuf, padBefore, len)
                    } else {
                        dev.seek(lba.toLong() * blockSize.toLong())
                        dev.write(writeBuf, padBefore, len)
                    }
                    System.arraycopy(writeBuf, padBefore, shadow, lba * blockSize, len)

                    if (round % 10 == 0) {
                        dev.flush()
                    }

                    val readBuf = ByteArray(padBefore + len + padAfter)
                    if (round % 3 == 0) {
                        dev.readBlocks(lba.toLong(), readBuf, padBefore, len)
                    } else {
                        dev.seek(lba.toLong() * blockSize.toLong())
                        dev.read(readBuf, padBefore, len)
                    }
                    assertArrayEquals(
                        writeBuf.copyOfRange(padBefore, padBefore + len),
                        readBuf.copyOfRange(padBefore, padBefore + len),
                    )
                }

                // Final full-disk readback verification.
                val full = ByteArray(shadow.size)
                dev.readBlocks(0L, full)
                assertArrayEquals(shadow, full)
            }
        }
    }
}
