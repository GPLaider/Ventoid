package io.github.gplaider.libusboid

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

class BulkOnlyTransportFaultTest {
    private fun fastConfig(
        lun: Byte = 0,
        maxOutChunkBytes: Int = 4096,
        maxInChunkBytes: Int = 16384,
        sleeps: MutableList<Long> = mutableListOf(),
    ) = ScsiBlockDeviceConfig(
        lun = lun,
        maxOutChunkBytes = maxOutChunkBytes,
        maxInChunkBytes = maxInChunkBytes,
        cswRetryDelayMs = 20L,
        sleeper = Sleeper { sleeps.add(it) },
    )

    @Test
    fun zeroByteBulkInTerminatesFinitelyTriggersRecoveryAndZeroesReadBuffer() {
        val pipe = FakeUsbStoragePipe()
        val transport = BulkOnlyTransport(pipe, fastConfig())
        // First bulkIn (data phase) returns 0 bytes; must terminate immediately instead of looping.
        pipe.bulkInOverrides.addLast { _, _, _ -> 0 }

        val buf = ByteArray(512) { 0x5A }
        try {
            transport.command(Scsi.read10(0, 1), buf, 512, dataIn = true)
            fail("Expected IOException")
        } catch (error: IOException) {
            assertTrue(error.message!!.contains("Bulk transfer failed"))
        }

        // Read buffer must be invalidated (zeroed) on failure.
        assertArrayEquals(ByteArray(512), buf)
        // BOT reset + 2x CLEAR_HALT must have run.
        assertTrue(pipe.controlTransfers.any { it.request == BulkOnlyConstants.MASS_STORAGE_RESET })
        assertFalse(transport.isFaulted)
    }

    @Test
    fun partialOutThenNegativeFailsAndRecovers() {
        val pipe = FakeUsbStoragePipe()
        val transport = BulkOnlyTransport(pipe, fastConfig(maxOutChunkBytes = 512))
        // CBW passes (override returns null), first 512B chunk returns 256B, second returns -1.
        pipe.bulkOutOverrides.addLast { _, _, _ -> null }
        pipe.bulkOutOverrides.addLast { _, _, _ -> 256 }
        pipe.bulkOutOverrides.addLast { _, _, _ -> -1 }

        try {
            transport.command(Scsi.write10(0, 2), ByteArray(1024), 1024, dataIn = false)
            fail("Expected IOException")
        } catch (error: IOException) {
            assertTrue(error.message!!.contains("expected=1024 actual=256"))
        }
        assertTrue(pipe.controlTransfers.any { it.request == BulkOnlyConstants.MASS_STORAGE_RESET })
    }

    @Test
    fun cswStallClearsInHaltSleepsAndRetriesOnceSuccessfully() {
        val sleeps = mutableListOf<Long>()
        val pipe = FakeUsbStoragePipe()
        val pattern = ByteArray(512) { (it and 0xff).toByte() }
        pipe.setBlock(0L, pattern)
        val transport = BulkOnlyTransport(pipe, fastConfig(sleeps = sleeps))

        // First bulkIn (data phase) succeeds normally; second bulkIn (CSW) stalls once (-1), third succeeds.
        pipe.bulkInOverrides.addLast { _, _, _ -> null }
        pipe.bulkInOverrides.addLast { _, _, _ -> -1 }

        val buf = ByteArray(512)
        transport.command(Scsi.read10(0, 1), buf, 512, dataIn = true)

        assertArrayEquals(pattern, buf)
        assertEquals(listOf(20L), sleeps)
        assertEquals(1, pipe.commands.size) // Original command was NOT re-issued.
        assertTrue(
            pipe.controlTransfers.any {
                it.request == BulkOnlyConstants.USB_REQ_CLEAR_FEATURE &&
                    it.index == pipe.inEndpointAddress
            },
        )
    }

    @Test
    fun invalidCswSignatureTriggersRecoveryAndZeroesReadBuffer() {
        val pipe = FakeUsbStoragePipe()
        pipe.setBlock(0L, ByteArray(512) { 0x7F })
        pipe.nextCswTransform = { csw ->
            csw.copyOf().also {
                ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN).putInt(0, 0xDEADBEEF.toInt())
            }
        }
        val transport = BulkOnlyTransport(pipe, fastConfig())
        val buf = ByteArray(512) { 0x33 }

        try {
            transport.command(Scsi.read10(0, 1), buf, 512, dataIn = true)
            fail("Expected IOException")
        } catch (error: IOException) {
            assertTrue(error.message!!.contains("Invalid CSW signature"))
        }
        assertArrayEquals(ByteArray(512), buf)
        assertTrue(pipe.controlTransfers.any { it.request == BulkOnlyConstants.MASS_STORAGE_RESET })
    }

    @Test
    fun mismatchedCswTagTriggersRecoveryAndZeroesReadBuffer() {
        val pipe = FakeUsbStoragePipe()
        pipe.setBlock(0L, ByteArray(512) { 0x22 })
        pipe.nextCswTransform = { csw ->
            csw.copyOf().also {
                ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN).putInt(4, 9999)
            }
        }
        val transport = BulkOnlyTransport(pipe, fastConfig())
        val buf = ByteArray(512)

        try {
            transport.command(Scsi.read10(0, 1), buf, 512, dataIn = true)
            fail("Expected IOException")
        } catch (error: IOException) {
            assertTrue(error.message!!.contains("Mismatched CSW tag"))
        }
        assertArrayEquals(ByteArray(512), buf)
    }

    @Test
    fun passedCswWithNonZeroUnsignedResidueFailsAndRecovers() {
        val pipe = FakeUsbStoragePipe()
        pipe.setBlock(0L, ByteArray(512) { 0x11 })
        pipe.nextCswTransform = { csw ->
            csw.copyOf().also {
                ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN).putInt(8, 0x8000_0000.toInt())
            }
        }
        val transport = BulkOnlyTransport(pipe, fastConfig())
        val buf = ByteArray(512)

        try {
            transport.command(Scsi.read10(0, 1), buf, 512, dataIn = true)
            fail("Expected IOException")
        } catch (error: IOException) {
            assertTrue(error.message!!.contains("residue=${0x8000_0000L}"))
        }
        assertArrayEquals(ByteArray(512), buf)
        assertTrue(pipe.controlTransfers.any { it.request == BulkOnlyConstants.MASS_STORAGE_RESET })
    }

    private fun syntheticPhase(): FakeUsbStoragePipe = FakeUsbStoragePipe().apply {
        nextCswTransform = { csw ->
            csw.copyOf().also { it[12] = BulkOnlyConstants.CSW_STATUS_PHASE_ERROR.toByte() }
        }
    }

    @Test
    fun phaseErrorAfterWriteStopsAfterResetEvenWhenRequestSenseWouldSucceed() {
        val pipe = syntheticPhase()
        val transport = BulkOnlyTransport(pipe, fastConfig())
        val error = assertThrows(ScsiCommandException::class.java) {
            transport.command(Scsi.write10(0, 1), ByteArray(512), 512, dataIn = false)
        }
        assertEquals(BulkOnlyConstants.CSW_STATUS_PHASE_ERROR, error.status)
        assertEquals(3, pipe.controlTransfers.size)
        assertEquals(listOf(Scsi.WRITE_10), pipe.commands.map { it.opcode })
        assertTrue(error.sense == null)
    }

    @Test
    fun phaseErrorOnSyncDoesNotReadSenseAfterReset() {
        val pipe = syntheticPhase()
        val transport = BulkOnlyTransport(pipe, fastConfig())
        val error = assertThrows(ScsiCommandException::class.java) {
            transport.command(Scsi.synchronizeCache10(), null, 0, dataIn = false)
        }
        assertEquals(BulkOnlyConstants.CSW_STATUS_PHASE_ERROR, error.status)
        assertEquals(3, pipe.controlTransfers.size)
        assertEquals(listOf(Scsi.SYNCHRONIZE_CACHE_10), pipe.commands.map { it.opcode })
        assertTrue(error.sense == null)
    }

    @Test
    fun passThroughPhaseErrorPreservesTheStatusWithoutCommandsAfterReset() {
        val pipe = syntheticPhase()
        val result = BulkOnlyTransport(pipe, fastConfig()).rawCommand(Scsi.testUnitReady(), null, 0, false)
        assertEquals(BulkOnlyConstants.CSW_STATUS_PHASE_ERROR, result.cswStatus)
        assertEquals(3, pipe.controlTransfers.size)
        assertEquals(listOf(Scsi.TEST_UNIT_READY), pipe.commands.map { it.opcode })
        assertTrue(result.senseBytes == null)
    }

    @Test
    fun genuineCommandFailureStillReportsSenseWithoutReset() {
        val pipe = FakeUsbStoragePipe().apply { turFailCount = 1 }
        val error = assertThrows(ScsiCommandException::class.java) {
            BulkOnlyTransport(pipe, fastConfig()).command(Scsi.testUnitReady(), null, 0, dataIn = false)
        }
        assertEquals(BulkOnlyConstants.CSW_STATUS_FAILED, error.status)
        assertEquals(listOf(Scsi.TEST_UNIT_READY, Scsi.REQUEST_SENSE), pipe.commands.map { it.opcode })
        val sense = checkNotNull(error.sense)
        assertEquals(2, sense.senseKey)
        assertEquals(4, sense.additionalSenseCode)
        assertEquals(1, sense.additionalSenseQualifier)
        assertTrue(pipe.controlTransfers.isEmpty())
    }

    @Test
    fun phaseErrorTriggersRecoveryAndThrowsScsiCommandException() {
        val pipe = FakeUsbStoragePipe()
        pipe.nextCswTransform = { csw ->
            csw.copyOf().also { it[12] = BulkOnlyConstants.CSW_STATUS_PHASE_ERROR.toByte() }
        }
        val transport = BulkOnlyTransport(pipe, fastConfig())

        try {
            transport.command(Scsi.testUnitReady(), null, 0, dataIn = false)
            fail("Expected ScsiCommandException")
        } catch (error: ScsiCommandException) {
            assertEquals(BulkOnlyConstants.CSW_STATUS_PHASE_ERROR, error.status)
        }
        assertTrue(pipe.controlTransfers.any { it.request == BulkOnlyConstants.MASS_STORAGE_RESET })
    }

    @Test
    fun failedResetRecoveryLatchesTransportFaultedAndBlocksSubsequentCommands() {
        val pipe = FakeUsbStoragePipe()
        pipe.resetControlResult = -1 // Recovery itself fails.
        pipe.nextCswTransform = { csw ->
            csw.copyOf().also {
                ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN).putInt(0, 0x12345678)
            }
        }
        val transport = BulkOnlyTransport(pipe, fastConfig())

        try {
            transport.command(Scsi.testUnitReady(), null, 0, dataIn = false)
            fail("Expected IOException")
        } catch (_: IOException) {
        }

        assertTrue(transport.isFaulted)

        val commandsBefore = pipe.commands.size
        try {
            transport.command(Scsi.testUnitReady(), null, 0, dataIn = false)
            fail("Expected TransportFaultedException")
        } catch (_: TransportFaultedException) {
        }
        try {
            transport.rawCommand(Scsi.inquiry(36), ByteArray(36), 36, dataIn = true)
            fail("Expected TransportFaultedException")
        } catch (_: TransportFaultedException) {
        }
        assertEquals(commandsBefore, pipe.commands.size)
    }

    @Test
    fun rawCommandPreservesCheckConditionResidueAnd32ByteDescriptorSense() {
        val pipe = FakeUsbStoragePipe()
        val satSense = ByteArray(32).apply {
            this[0] = 0x72
            this[1] = 0x01 // Recovered Error (CK_COND)
            this[7] = 14
            this[8] = 0x09
            this[9] = 0x0C
            this[13] = 0x01
            this[21] = 0x50
        }
        pipe.customCommandHandler = { cmd ->
            if (cmd.opcode == Scsi.ATA_PASSTHROUGH_16) {
                FakeUsbStoragePipe.CustomResponse(
                    status = BulkOnlyConstants.CSW_STATUS_FAILED,
                    residue = 128L,
                    sense = satSense,
                    stallDataPhase = true,
                )
            } else {
                null
            }
        }

        val transport = BulkOnlyTransport(pipe, fastConfig())
        val cdb = Scsi.ataPassthrough16(
            feature = 0xD0,
            sectorCount = 1,
            lbaLow = 0,
            lbaMid = 0x4F,
            lbaHigh = 0xC2,
            command = 0xB0,
            protocol = 4,
            tDirIn = true,
            ckCond = true,
        )
        val result = transport.rawCommand(cdb, ByteArray(512), 512, dataIn = true)

        assertFalse(result.passed)
        assertEquals(BulkOnlyConstants.CSW_STATUS_FAILED, result.cswStatus)
        assertEquals(128L, result.residue)
        assertEquals(0, result.bytesTransferred)
        assertNotNull(result.senseBytes)
        assertEquals(0x72, result.parsedSense?.responseCode)
        val ata = AtaSenseDescriptorParser.parse(result.senseBytes)
        assertNotNull(ata)
        assertEquals(0x50, ata!!.status)
    }

    @Test
    fun cbwTransmitsConfiguredLunAndAlignsOutChunksToMaxPacketSize() {
        val pipe = FakeUsbStoragePipe(outMaxPacketSize = 512)
        val transport = BulkOnlyTransport(pipe, fastConfig(lun = 3, maxOutChunkBytes = 1500))

        transport.command(Scsi.write10(0, 6), ByteArray(3072), 3072, dataIn = false)

        assertEquals(3.toByte(), pipe.commands.first().lun)
        // Non-final OUT chunks must be multiples of wMaxPacketSize (512): 1024, 1024, 1024.
        assertEquals(listOf(1024, 1024, 1024), pipe.outChunkSizes)
    }
}
