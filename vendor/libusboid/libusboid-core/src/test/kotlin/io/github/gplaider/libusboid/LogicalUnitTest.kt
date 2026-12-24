package io.github.gplaider.libusboid

import java.io.IOException
import org.junit.Assert.*
import org.junit.Test

class LogicalUnitTest {
    private class Reader(
        val max: Int = 1, val responseLength: Int = 1,
        val fake: FakeUsbStoragePipe = FakeUsbStoragePipe(interfaceId = 7, alternateSetting = 2),
    ) : UsbBulkPipe by fake {
        var queries = 0
        override fun controlTransfer(
            requestType: Int, request: Int, value: Int, index: Int,
            buffer: ByteArray, length: Int, timeoutMs: Int,
        ): Int {
            if (request != 254) return fake.controlTransfer(requestType,request,value,index,buffer,length,timeoutMs)
            assertTrue(fake.claimed)
            assertEquals(0xa1, requestType)
            assertEquals(0, value)
            assertEquals(7, index)
            assertEquals(1, length)
            queries++
            buffer[0] = max.toByte()
            return responseLength
        }
    }

    @Test fun standaloneProbeUsesOnlyControlAndCloses() {
        for (max in 0..15) {
            val pipe = Reader(max)
            assertEquals(max, ScsiBlockDevice.probeMaxLun(pipe))
            assertEquals(1, pipe.queries)
            assertTrue(pipe.fake.released && pipe.fake.closed)
            assertTrue(pipe.fake.commands.isEmpty() && pipe.fake.controlTransfers.isEmpty())
        }
    }

    @Test fun zeroWorksWithoutQueryOnSingleSlotDevices() {
        val pipe = Reader(responseLength = -1)
        ScsiBlockDevice(pipe).use { dev ->
            dev.init()
            assertEquals(0, dev.logicalUnit)
            assertEquals(0, pipe.queries)
        }
        for (length in listOf(-1,0)) assertNull(ScsiBlockDevice.probeMaxLun(Reader(responseLength = length)))
    }

    @Test fun unsupportedOrMalformedNonzeroNeverSendsCommands() {
        for (pipe in listOf(Reader(0),Reader(1,-1),Reader(1,0),Reader(1,2),Reader(16),Reader(255))) {
            val dev = ScsiBlockDevice(pipe,ScsiBlockDeviceConfig(lun = 1))
            assertThrows(IOException::class.java) { dev.init() }
            assertTrue(pipe.fake.commands.isEmpty())
            assertTrue(pipe.fake.released && pipe.fake.closed)
        }
    }

    @Test fun allCommandsIncludingFlushUseSelectedUnit() {
        val pipe = Reader(15)
        ScsiBlockDevice(pipe, ScsiBlockDeviceConfig(lun = 15)).use { dev ->
            dev.init()
            dev.writeVerified(7, ByteArray(512))
            assertEquals(15, dev.logicalUnit)
            assertEquals(1, pipe.queries)
            assertTrue(pipe.fake.commands.all { it.lun == 15.toByte() })
            assertEquals(1, pipe.fake.flushCount)
        }
    }

    @Test fun emptySlotStopsImmediatelyForFixedAndDescriptorSense() {
        for (response in listOf(0x70, 0x72)) for (qualifier in 0..4) {
            val pipe = Reader()
            val sense = ByteArray(18)
            sense[0] = response.toByte()
            if (response == 0x70) {
                sense[2] = 2
                sense[7] = 10
                sense[12] = 0x3a
                sense[13] = qualifier.toByte()
            } else {
                sense[1] = 2
                sense[2] = 0x3a
                sense[3] = qualifier.toByte()
            }
            pipe.fake.customCommandHandler = {
                if (it.opcode == Scsi.TEST_UNIT_READY) FakeUsbStoragePipe.CustomResponse(1, sense = sense) else null
            }
            val dev = ScsiBlockDevice(pipe, ScsiBlockDeviceConfig(lun = 1, sleeper = Sleeper { fail("Retried empty slot") }))
            val error = assertThrows(MediumNotPresentException::class.java) { dev.init() }
            assertEquals(1, error.logicalUnit)
            assertEquals(listOf(Scsi.TEST_UNIT_READY, Scsi.REQUEST_SENSE), pipe.fake.commands.map { it.opcode })
            assertTrue(pipe.fake.commands.all { it.lun == 1.toByte() })
            assertTrue(pipe.fake.released && pipe.fake.closed)
        }
    }

    @Test fun shortSenseConsumesExactlyOneStatusAndChecksResidue() {
        for (residue in listOf(10L, 0L, 11L)) {
            val pipe = Reader()
            pipe.fake.customCommandHandler = {
                when (it.opcode) {
                    Scsi.TEST_UNIT_READY -> FakeUsbStoragePipe.CustomResponse(1)
                    Scsi.REQUEST_SENSE -> FakeUsbStoragePipe.CustomResponse(
                        0, residue, dataIn = byteArrayOf(0x72, 2, 0x3a, 0, 0, 0, 0, 0),
                    )
                    else -> null
                }
            }
            val dev = ScsiBlockDevice(pipe, ScsiBlockDeviceConfig(lun = 1, readyMaxAttempts = 1))
            val error = assertThrows(IOException::class.java) { dev.init() }
            assertEquals(residue == 10L, error is MediumNotPresentException)
            assertEquals(3, pipe.fake.controlTransfers.size)
        }
    }

    @Test fun transientUnsupportedLunCanRecoverOnPopulatedSlot() {
        val pipe = Reader()
        var attempt = 0
        pipe.fake.customCommandHandler = {
            if (it.opcode == Scsi.TEST_UNIT_READY && attempt++ == 0) {
                FakeUsbStoragePipe.CustomResponse(1, sense = byteArrayOf(0x72, 5, 0x25, 0))
            } else null
        }
        ScsiBlockDevice(pipe, ScsiBlockDeviceConfig(lun = 1, sleeper = Sleeper {})).use {
            it.init()
            assertEquals(2, attempt)
        }
    }

    @Test fun deferredMissingMediaDoesNotDescribeCurrentSlot() {
        val pipe = Reader()
        var attempt = 0
        pipe.fake.customCommandHandler = {
            if (it.opcode == Scsi.TEST_UNIT_READY && attempt++ == 0) {
                FakeUsbStoragePipe.CustomResponse(1, sense = byteArrayOf(0x73,2,0x3a,0))
            } else null
        }
        var waits = 0
        ScsiBlockDevice(pipe, ScsiBlockDeviceConfig(lun = 1, sleeper = Sleeper { waits++ })).use {
            it.init()
            assertEquals(1, waits)
            assertEquals(2, attempt)
        }
    }

    @Test fun waitOnlyBetweenAttempts() {
        val pipe = Reader().apply { fake.turFailCount = 3 }
        var waits = 0
        val dev = ScsiBlockDevice(pipe, ScsiBlockDeviceConfig(readyMaxAttempts = 3, sleeper = Sleeper { waits++ }))
        val error = assertThrows(IOException::class.java) { dev.init() }
        assertFalse(error is MediumNotPresentException)
        assertEquals(2, waits)
        assertTrue(pipe.fake.closed)
    }

    @Test fun failedClaimDoesNotReleaseAnUnownedInterface() {
        val pipe = Reader().apply { fake.claimInterfaceResult = false }
        assertThrows(IOException::class.java) { ScsiBlockDevice.probeMaxLun(pipe) }
        assertTrue(pipe.fake.closed)
        assertFalse(pipe.fake.released)
        assertEquals(0, pipe.queries)
    }

    @Test fun failedAlternateSelectionPreventsProbe() {
        val pipe = Reader().apply { fake.setInterfaceResult = false }
        assertThrows(IOException::class.java) { ScsiBlockDevice.probeMaxLun(pipe) }
        assertTrue(pipe.fake.closed && pipe.fake.released)
        assertEquals(0, pipe.queries)
    }
}
