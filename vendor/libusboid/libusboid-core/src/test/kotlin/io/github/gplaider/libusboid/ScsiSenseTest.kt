package io.github.gplaider.libusboid

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class ScsiSenseTest {
    @Test
    fun parsesFixedAndDescriptorFormatSense() {
        val fixed = ByteArray(18).apply {
            this[0] = 0x70
            this[2] = 0x03 // Medium Error
            this[12] = 0x11
            this[13] = 0x00
        }
        val parsedFixed = ScsiSense.parse(fixed)
        assertEquals(0x70, parsedFixed.responseCode)
        assertEquals(0x03, parsedFixed.senseKey)
        assertEquals(0x11, parsedFixed.additionalSenseCode)
        assertEquals(0x00, parsedFixed.additionalSenseQualifier)

        val descriptor = ByteArray(22).apply {
            this[0] = 0x72
            this[1] = 0x05 // Illegal Request
            this[2] = 0x20 // Invalid command
            this[3] = 0x00
        }
        val parsedDescriptor = ScsiSense.parse(descriptor)
        assertEquals(0x72, parsedDescriptor.responseCode)
        assertEquals(0x05, parsedDescriptor.senseKey)
        assertEquals(0x20, parsedDescriptor.additionalSenseCode)
        assertEquals(0x00, parsedDescriptor.additionalSenseQualifier)
    }

    @Test
    fun parsesSatAtaReturnDescriptor() {
        val sense = ByteArray(22).apply {
            this[0] = 0x72
            this[7] = 14 // additional sense length
            this[8] = 0x09 // ATA Return Descriptor
            this[9] = 0x0C // descriptor length
            this[11] = 0x04 // error
            this[13] = 0x01 // sectorCount
            this[15] = 0x10 // lbaLow
            this[17] = 0x4F // lbaMid
            this[19] = 0xC2.toByte() // lbaHigh
            this[20] = 0xA0.toByte() // device
            this[21] = 0x50 // status
        }
        val regs = AtaSenseDescriptorParser.parse(sense)
        assertNotNull(regs)
        assertEquals(0x04, regs!!.error)
        assertEquals(0x01, regs.sectorCount)
        assertEquals(0x10, regs.lbaLow)
        assertEquals(0x4F, regs.lbaMid)
        assertEquals(0xC2, regs.lbaHigh)
        assertEquals(0xA0, regs.device)
        assertEquals(0x50, regs.status)
    }

    @Test
    fun unsupportedSynchronizeCacheIsNonFatalFlushCase() {
        val invalidCommand = ScsiCommandException(
            commandName = "SYNCHRONIZE CACHE(10)",
            status = 1,
            residue = 0L,
            sense = ScsiSense(0x70, 0x05, 0x20, 0x00),
        )
        val invalidField = ScsiCommandException(
            commandName = "SYNCHRONIZE CACHE(16)",
            status = 1,
            residue = 0L,
            sense = ScsiSense(0x70, 0x05, 0x24, 0x00),
        )
        val invalidParameterList = ScsiCommandException(
            commandName = "SYNCHRONIZE CACHE(10)",
            status = 1,
            residue = 0L,
            sense = ScsiSense(0x70, 0x05, 0x26, 0x00),
        )

        assertTrue(invalidCommand.isUnsupportedSynchronizeCache())
        assertTrue(invalidField.isUnsupportedSynchronizeCache())
        assertTrue(invalidParameterList.isUnsupportedSynchronizeCache())
    }

    @Test
    fun writeErrorsRemainFatal() {
        val writeFailure = ScsiCommandException(
            commandName = "WRITE(10)",
            status = 1,
            residue = 0L,
            sense = ScsiSense(0x70, 0x05, 0x20, 0x00),
        )
        val writeInvalidParameterList = ScsiCommandException(
            commandName = "WRITE(10)",
            status = 1,
            residue = 0L,
            sense = ScsiSense(0x70, 0x05, 0x26, 0x00),
        )
        val mediumError = ScsiCommandException(
            commandName = "SYNCHRONIZE CACHE(10)",
            status = 1,
            residue = 0L,
            sense = ScsiSense(0x70, 0x03, 0x11, 0x00),
        )

        assertFalse(writeFailure.isUnsupportedSynchronizeCache())
        assertFalse(writeInvalidParameterList.isUnsupportedSynchronizeCache())
        assertFalse(mediumError.isUnsupportedSynchronizeCache())
    }

    @Test
    fun writeUncertainExceptionPreservesScsiSenseAndPosition() {
        val writeFailure = ScsiCommandException(
            commandName = "WRITE(10)",
            status = 1,
            residue = 512,
            sense = ScsiSense(0x70, 0x03, 0x11, 0x00),
        )
        val uncertain = WriteUncertainException(
            byteOffset = 1_048_576L,
            lba = 2048L,
            blocks = 128,
            cause = writeFailure,
        )
        val asIo: IOException = uncertain
        assertEquals(uncertain.message, asIo.message)
        assertEquals(1_048_576L, uncertain.byteOffset)
        assertEquals(2048L, uncertain.lba)
        assertEquals(128, uncertain.blocks)
        assertTrue(uncertain.message!!.contains("byte offset 1048576"))
        assertTrue(uncertain.message!!.contains("LBA 2048"))
        assertTrue(uncertain.message!!.contains("blocks 128"))
        assertTrue(uncertain.message!!.contains("Completion is unknown; verify media before retrying."))
        assertTrue(uncertain.message!!.contains(writeFailure.message!!))
    }
}
