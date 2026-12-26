package com.ventoid.app.installer

import com.ventoid.app.MemoryBlockDeviceDriver
import com.ventoid.app.inspect.DriveInspector
import com.ventoid.app.inspect.PartitionStyle
import com.ventoid.app.usb.LibusboidBlockDevice
import com.ventoid.app.usb.UsbMassStorageHelper
import io.github.gplaider.libusboid.BulkOnlyConstants
import io.github.gplaider.libusboid.FakeUsbStoragePipe
import io.github.gplaider.libusboid.Scsi
import io.github.gplaider.libusboid.ScsiBlockDevice
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.security.MessageDigest

/**
 * Offline integration coverage for VentoyUpdater running over the production
 * probe-first libusboid open config and adapter stack, backed by a sparse fake
 * USB mass-storage pipe that rejects class resets.
 */
class ProbeFirstUpdateTest {

    @Test
    fun `probe first update refreshes older MBR install without reset`() {
        runProbeFirstUpdate(useGpt = false)
    }

    @Test
    fun `probe first update refreshes older GPT install without reset`() {
        runProbeFirstUpdate(useGpt = true)
    }

    private fun runProbeFirstUpdate(useGpt: Boolean) {
        val sectorSize = VentoyConstants.SECTOR_SIZE
        val previousAssets = System.getProperty("ventoid.qemu.previous.assets", "").orEmpty()
        assumeTrue(
            previousAssets.isNotBlank(),
            "Set -Dventoid.qemu.previous.assets to the previous release assets directory",
        )
        val previousDir = File(previousAssets)
        val oldBootFile = File(previousDir, "boot.img")
        val oldCoreFile = File(previousDir, "core.img")
        val oldDiskFile = File(previousDir, "ventoy.disk.img")
        assumeTrue(
            oldBootFile.isFile && oldCoreFile.isFile && oldDiskFile.isFile,
            "Previous release assets are missing in $previousAssets",
        )

        val expectedStyle = if (useGpt) PartitionStyle.GPT else PartitionStyle.MBR
        val driver = MemoryBlockDeviceDriver(DISK_BYTES, sectorSize)
        val oldDiskImg = oldDiskFile.readBytes()
        val previousVersion = DriveInspector.readBundledVentoyVersion(oldDiskImg)
            ?: error("previous Ventoy version unreadable")
        VentoyInstaller(driver).install(
            bootImg = oldBootFile.readBytes(),
            coreImg = oldCoreFile.readBytes(),
            ventoyDiskImg = oldDiskImg,
            useGpt = useGpt,
        )

        val bootImg = readAsset("boot/boot.img")
        val coreImg = readAsset("boot/core.img")
        val targetDiskImg = readAsset("ventoy/ventoy.disk.img")
        val targetVersion = DriveInspector.readBundledVentoyVersion(targetDiskImg)
            ?: error("bundled version unreadable")
        assertTrue(
            DriveInspector.compareVersions(previousVersion, targetVersion) < 0,
            "previous assets must be older than bundled assets",
        )

        val initialReport = DriveInspector(driver).inspect(targetDiskImg)
        assertTrue(initialReport.ventoyDetected, "installed fixture must be detected as Ventoy")
        assertEquals(expectedStyle, initialReport.partitionStyle)
        assertEquals(previousVersion, initialReport.ventoyVersion)
        val layout = initialReport.ventoyLayout ?: error("Ventoy layout unavailable")

        val dataStartSector = VentoyUpdater.RESERVED_TAIL_SECTOR + VentoyUpdater.RESERVED_TAIL_SECTORS
        val dataEndSector = layout.efiStartSector.toLong()
        assertTrue(
            dataEndSector > dataStartSector,
            "data partition range must be non-empty",
        )
        assertTrue(
            MARKER_SECTOR >= dataStartSector &&
                MARKER_SECTOR + MARKER_SECTORS <= dataEndSector,
            "marker must lie inside the data partition",
        )

        val marker = ByteArray(MARKER_SECTORS * sectorSize) { index -> (index % 251).toByte() }
        marker.copyInto(driver.backingBuffer, (MARKER_SECTOR * sectorSize).toInt())

        val dataStartOffset = (dataStartSector * sectorSize).toInt()
        val dataLength = ((dataEndSector - dataStartSector) * sectorSize).toInt()
        assertTrue(
            dataStartOffset >= 0 && dataLength > 0 &&
                dataStartOffset + dataLength <= driver.backingBuffer.size,
            "data partition must lie inside the simulated disk",
        )
        val expectedDataHash = sha256(driver.backingBuffer, dataStartOffset, dataLength)

        val pipe = FakeUsbStoragePipe(
            lastBlockAddress = driver.blocks - 1,
            reportedBlockSize = sectorSize,
        ).apply {
            resetControlResult = -1
            seedNonzeroBlocks(driver.backingBuffer, sectorSize)
        }

        val update = ScsiBlockDevice(pipe, UsbMassStorageHelper.ventoidUsbOpenConfig).use { disk ->
            disk.init()
            val blockDevice = LibusboidBlockDevice(disk)
            VentoyUpdater(blockDevice).update(
                bootImg = bootImg,
                coreImg = coreImg,
                ventoyDiskImg = targetDiskImg,
            )
        }

        assertEquals(expectedStyle, update.partitionStyle)
        assertEquals(previousVersion, update.previousVersion)
        assertEquals(targetVersion, update.installedVersion)

        val actualDataHash = sha256Storage(pipe, dataStartSector, dataEndSector - dataStartSector, sectorSize)
        assertArrayEquals(
            expectedDataHash,
            actualDataHash,
            "data partition must be byte-identical after the update",
        )
        assertArrayEquals(
            marker,
            readStorageSectors(pipe, MARKER_SECTOR, MARKER_SECTORS, sectorSize),
            "data partition marker must survive the update",
        )

        assertTrue(
            pipe.controlTransfers.none { it.request == BulkOnlyConstants.MASS_STORAGE_RESET },
            "probe-first update must not send MASS_STORAGE_RESET",
        )
        val writeCount = pipe.commands.count {
            it.opcode == Scsi.WRITE_10 || it.opcode == Scsi.WRITE_16
        }
        assertTrue(writeCount > 0, "expected SCSI writes during the update")
        assertTrue(pipe.flushCount > 0, "expected SYNCHRONIZE CACHE during verified writes")
        val readCount = pipe.commands.count {
            it.opcode == Scsi.READ_10 || it.opcode == Scsi.READ_16
        }
        assertTrue(readCount > 0, "expected readback commands for verification")
        assertTrue(pipe.released, "closing the disk must release the interface")
        assertTrue(pipe.closed, "closing the disk must close the pipe")
    }

    private fun FakeUsbStoragePipe.seedNonzeroBlocks(image: ByteArray, sectorSize: Int) {
        require(image.size % sectorSize == 0) { "image size must be a multiple of sector size" }
        val blockCount = image.size / sectorSize
        val block = ByteArray(sectorSize)
        for (lba in 0 until blockCount) {
            System.arraycopy(image, lba * sectorSize, block, 0, sectorSize)
            if (block.any { it.toInt() != 0 }) {
                setBlock(lba.toLong(), block)
            }
        }
    }

    private fun sha256(buffer: ByteArray, offset: Int, length: Int): ByteArray =
        MessageDigest.getInstance("SHA-256")
            .apply { update(buffer, offset, length) }
            .digest()

    private fun sha256Storage(
        pipe: FakeUsbStoragePipe,
        startSector: Long,
        sectorCount: Long,
        sectorSize: Int,
    ): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")
        val zeroBlock = ByteArray(sectorSize)
        for (index in 0 until sectorCount) {
            val block = pipe.blocks[startSector + index] ?: zeroBlock
            digest.update(block, 0, sectorSize)
        }
        return digest.digest()
    }

    private fun readStorageSectors(
        pipe: FakeUsbStoragePipe,
        startSector: Long,
        sectorCount: Int,
        sectorSize: Int,
    ): ByteArray {
        val result = ByteArray(sectorCount * sectorSize)
        for (index in 0 until sectorCount) {
            val block = pipe.getBlock(startSector + index)
            System.arraycopy(block, 0, result, index * sectorSize, sectorSize)
        }
        return result
    }

    private fun readAsset(relativePath: String): ByteArray {
        val asset = listOf(
            File("src/main/assets", relativePath),
            File("app/src/main/assets", relativePath),
            File("../app/src/main/assets", relativePath),
        ).firstOrNull(File::isFile)
            ?: error("Could not locate bundled asset $relativePath")
        return asset.readBytes()
    }

    private companion object {
        const val DISK_BYTES = 64L * 1024 * 1024
        const val MARKER_SECTOR = 8192L
        const val MARKER_SECTORS = 4
    }
}
