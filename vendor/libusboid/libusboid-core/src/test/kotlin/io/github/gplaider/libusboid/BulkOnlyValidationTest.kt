package io.github.gplaider.libusboid

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException

class BulkOnlyValidationTest {
    @Test
    fun cswResidueParsesAsUnsigned32Bit() {
        val highBit = BulkOnlyValidation.parseCswResidueUnsigned(0x8000_0000.toInt())
        assertEquals(0x8000_0000L, highBit)

        val max = BulkOnlyValidation.parseCswResidueUnsigned(-1)
        assertEquals(0xffff_ffffL, max)

        val zero = BulkOnlyValidation.parseCswResidueUnsigned(0)
        assertEquals(0L, zero)

        val small = BulkOnlyValidation.parseCswResidueUnsigned(512)
        assertEquals(512L, small)
    }

    @Test
    fun zeroLengthControlOnlyNegativeFails() {
        assertTrue(BulkOnlyValidation.isZeroLengthControlTransferOk(0))
        assertTrue(BulkOnlyValidation.isZeroLengthControlTransferOk(1))
        assertFalse(BulkOnlyValidation.isZeroLengthControlTransferOk(-1))
        assertFalse(BulkOnlyValidation.isZeroLengthControlTransferOk(-32))
    }

    @Test
    fun zeroLengthControlFailureMessageNamesStepAndIds() {
        val resetMsg = BulkOnlyValidation.zeroLengthControlFailureMessage(
            step = "MASS_STORAGE_RESET",
            result = -1,
            interfaceId = 2,
        )
        assertTrue(resetMsg.contains("MASS_STORAGE_RESET"))
        assertTrue(resetMsg.contains("result=-1"))
        assertTrue(resetMsg.contains("interfaceId=2"))

        val haltMsg = BulkOnlyValidation.zeroLengthControlFailureMessage(
            step = "CLEAR_FEATURE(ENDPOINT_HALT)",
            result = -32,
            endpointAddress = 0x81,
        )
        assertTrue(haltMsg.contains("CLEAR_FEATURE(ENDPOINT_HALT)"))
        assertTrue(haltMsg.contains("endpointAddress=0x81"))
    }

    @Test
    fun requireZeroLengthControlThrowsOnNegative() {
        requireZeroLengthControlOk(result = 0, step = "MASS_STORAGE_RESET", interfaceId = 0)
        try {
            requireZeroLengthControlOk(result = -1, step = "MASS_STORAGE_RESET", interfaceId = 1)
            fail("Expected IOException")
        } catch (error: IOException) {
            assertTrue(error.message!!.contains("MASS_STORAGE_RESET"))
            assertTrue(error.message!!.contains("interfaceId=1"))
        }
    }

    @Test
    fun cswPassedWithResidueMessageIncludesUnsignedResidue() {
        val msg = BulkOnlyValidation.cswPassedWithUnexpectedResidueMessage(
            commandName = "READ(10)",
            status = 0,
            residue = 0x8000_0000L,
            dataLength = 4096,
        )
        assertTrue(msg.contains("READ(10)"))
        assertTrue(msg.contains("residue=${0x8000_0000L}"))
        assertTrue(msg.contains("dataLength=4096"))
    }

    @Test
    fun setInterfacePolicyHardFailsOnlyForNonZeroAlternateSetting() {
        assertFalse(BulkOnlyValidation.setInterfaceFailureIsHard(0))
        assertTrue(BulkOnlyValidation.setInterfaceFailureIsHard(1))
        assertTrue(BulkOnlyValidation.setInterfaceFailureIsHard(2))
    }

    @Test
    fun blockSizeValidationAcceptsOnlyPowerOfTwoInRange() {
        assertTrue(BulkOnlyValidation.isValidBlockSize(512))
        assertTrue(BulkOnlyValidation.isValidBlockSize(1024))
        assertTrue(BulkOnlyValidation.isValidBlockSize(4096))
        assertTrue(BulkOnlyValidation.isValidBlockSize(65536))

        assertFalse(BulkOnlyValidation.isValidBlockSize(0))
        assertFalse(BulkOnlyValidation.isValidBlockSize(-512))
        assertFalse(BulkOnlyValidation.isValidBlockSize(256))
        assertFalse(BulkOnlyValidation.isValidBlockSize(513))
        assertFalse(BulkOnlyValidation.isValidBlockSize(131072))
    }

    @Test
    fun checkedCapacityBytesValidatesGeometryAndOverflow() {
        assertEquals(512L, BulkOnlyValidation.checkedCapacityBytes(0L, 512))
        assertEquals(0x8000_0000L * 512L, BulkOnlyValidation.checkedCapacityBytes(0x7fff_ffffL, 512))

        try {
            BulkOnlyValidation.checkedCapacityBytes(-1L, 512)
            fail("Expected IOException for negative lastLba")
        } catch (_: IOException) {
        }

        try {
            BulkOnlyValidation.checkedCapacityBytes(Long.MAX_VALUE / 512L, 512)
            fail("Expected IOException for byte-count overflow")
        } catch (_: IOException) {
        }

        try {
            BulkOnlyValidation.checkedCapacityBytes(100L, 500)
            fail("Expected IOException for non-power-of-two blockSize")
        } catch (_: IOException) {
        }
    }
}
