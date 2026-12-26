package com.ventoid.app.usb

import io.github.gplaider.libusboid.BulkOnlyConstants
import io.github.gplaider.libusboid.FakeUsbStoragePipe
import io.github.gplaider.libusboid.Scsi
import io.github.gplaider.libusboid.ScsiBlockDevice
import io.github.gplaider.libusboid.WriteUncertainException
import java.io.IOException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class UsbOpenCompatibilityTest {
    private companion object {
        const val BLOCK = 512
        const val LAST_BLOCK = 63L
    }

    private val productionConfig get() = UsbMassStorageHelper.ventoidUsbOpenConfig

    private fun FakeUsbStoragePipe.requests(): List<Int> =
        controlTransfers.map { it.request }

    private fun FakeUsbStoragePipe.since(mark: Int) =
        commands.subList(mark, commands.size).toList()

    private fun isWriteOpcode(opcode: Int) =
        opcode == Scsi.WRITE_10 || opcode == Scsi.WRITE_16

    @Test
    fun strictDefaultReportsResetFailureBeforeScsiAndReleases() {
        val pipe = FakeUsbStoragePipe(LAST_BLOCK, BLOCK).apply {
            resetControlResult = -1
        }

        val failure = assertThrows(IOException::class.java) {
            ScsiBlockDevice(pipe).init()
        }

        assertTrue(
            failure.message.orEmpty().contains("MASS_STORAGE_RESET"),
            "expected original reset failure, got ${failure.message}"
        )
        assertEquals(
            listOf(BulkOnlyConstants.MASS_STORAGE_RESET),
            pipe.requests(),
            "strict open must attempt the class reset first"
        )
        assertTrue(pipe.commands.isEmpty(), "strict open must not issue SCSI before reset")
        assertTrue(pipe.released, "failed strict open must release the interface")
        assertTrue(pipe.closed, "failed strict open must close the pipe")
    }

    @Test
    fun optInDefaultAltZeroProbesWithoutResetAndReadsCapacity() {
        val block = ByteArray(BLOCK) { index -> ((index * 7) and 0xff).toByte() }
        val pipe = FakeUsbStoragePipe(LAST_BLOCK, BLOCK).apply {
            resetControlResult = -1
            setBlock(1L, block)
        }

        ScsiBlockDevice(pipe, productionConfig).use { disk ->
            disk.init()

            assertEquals(BLOCK, disk.blockSize)
            assertEquals(LAST_BLOCK + 1, disk.blockCount)
            assertEquals((LAST_BLOCK + 1) * BLOCK, disk.sizeBytes)
            assertEquals(
                listOf(Scsi.TEST_UNIT_READY, Scsi.READ_CAPACITY_10),
                pipe.commands.map { it.opcode },
                "probe-first open must issue only TEST UNIT READY and READ CAPACITY"
            )
            assertTrue(
                pipe.requests().none { it == BulkOnlyConstants.MASS_STORAGE_RESET },
                "probe-first open must not send a class reset"
            )
            assertTrue(pipe.controlTransfers.isEmpty(), "probe-first open needs no control transfers")
            assertTrue(pipe.commands.none { isWriteOpcode(it.opcode) }, "open must not write")

            val out = ByteArray(BLOCK)
            assertEquals(BLOCK, disk.readBlocks(1L, out, 0, BLOCK))
            assertTrue(out.contentEquals(block), "capacity readback must return stored data")
        }

        assertTrue(pipe.released && pipe.closed)
    }

    @Test
    fun transportErrorWithFailedResetHardFailsAndReleases() {
        val pipe = FakeUsbStoragePipe(LAST_BLOCK, BLOCK).apply {
            resetControlResult = -1
            bulkOutOverrides.add { _, _, _ -> -1 }
        }

        assertThrows(IOException::class.java) {
            ScsiBlockDevice(pipe, productionConfig).init()
        }

        assertTrue(pipe.commands.isEmpty(), "failed CBW must not reach SCSI")
        assertTrue(
            pipe.requests().contains(BulkOnlyConstants.MASS_STORAGE_RESET),
            "transport recovery keeps strict reset attempts"
        )
        assertTrue(pipe.released, "failed recovery open must release the interface")
        assertTrue(pipe.closed, "failed recovery open must close the pipe")
        assertTrue(pipe.blocks.isEmpty(), "failed open must not write storage")
    }

    @Test
    fun nonzeroAlternateSettingRemainsStrictReset() {
        val pipe = FakeUsbStoragePipe(
            lastBlockAddress = LAST_BLOCK,
            reportedBlockSize = BLOCK,
            alternateSetting = 1,
        ).apply {
            resetControlResult = -1
        }

        val failure = assertThrows(IOException::class.java) {
            ScsiBlockDevice(pipe, productionConfig).init()
        }

        assertTrue(
            failure.message.orEmpty().contains("MASS_STORAGE_RESET"),
            "nonzero alternate setting must keep the reset failure, got ${failure.message}"
        )
        assertEquals(listOf(BulkOnlyConstants.MASS_STORAGE_RESET), pipe.requests())
        assertTrue(pipe.commands.isEmpty(), "nonzero alternate setting must reset before SCSI")
        assertTrue(pipe.released && pipe.closed)
    }

    @Test
    fun writeFailureNeverReplaysInOptInPath() {
        val pipe = FakeUsbStoragePipe(LAST_BLOCK, BLOCK).apply {
            resetControlResult = -1
        }

        ScsiBlockDevice(pipe, productionConfig).use { disk ->
            disk.init()
            pipe.bulkOutOverrides.add { _, _, _ -> null }
            pipe.bulkOutOverrides.add { _, _, _ -> -1 }
            val mark = pipe.commands.size
            val payload = ByteArray(BLOCK) { 0x33 }

            val failure = assertThrows(IOException::class.java) {
                disk.writeVerifiedBatch(4L, payload, 0, BLOCK)
            }

            assertTrue(failure is WriteUncertainException, "got ${failure.javaClass.name}")
            val issued = pipe.since(mark)
            assertEquals(
                1,
                issued.count { isWriteOpcode(it.opcode) },
                "failed write must not be replayed"
            )
            assertTrue(issued.none { it.opcode == Scsi.READ_10 || it.opcode == Scsi.READ_16 })
            assertTrue(pipe.blocks.isEmpty(), "failed write must not alter storage")
        }
    }

    @Test
    fun optInRecoversFromTurTransportErrorWhenResetSucceeds() {
        val pipe = FakeUsbStoragePipe(LAST_BLOCK, BLOCK).apply {
            bulkOutOverrides.add { _, _, _ -> -1 }
        }

        ScsiBlockDevice(pipe, productionConfig).use { disk ->
            disk.init()
            assertEquals(BLOCK, disk.blockSize)
            assertEquals(LAST_BLOCK + 1, disk.blockCount)
        }

        assertTrue(
            pipe.requests().contains(BulkOnlyConstants.MASS_STORAGE_RESET),
            "transport error on TUR must invoke reset recovery"
        )
        assertTrue(
            pipe.controlTransfers.any {
                it.request == BulkOnlyConstants.USB_REQ_CLEAR_FEATURE &&
                    it.value == BulkOnlyConstants.USB_FEATURE_ENDPOINT_HALT
            },
            "successful reset recovery must clear endpoint halt"
        )
        assertEquals(
            listOf(Scsi.TEST_UNIT_READY, Scsi.READ_CAPACITY_10),
            pipe.commands.map { it.opcode },
            "TUR retry must follow the successful reset"
        )
    }
}
