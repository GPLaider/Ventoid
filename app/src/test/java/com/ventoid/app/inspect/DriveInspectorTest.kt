package com.ventoid.app.inspect

import com.ventoid.app.MemoryBlockDeviceDriver
import com.ventoid.app.TestBootAssets
import com.ventoid.app.installer.VentoyConstants
import com.ventoid.app.installer.VentoyInstaller
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DriveInspectorTest {

    private val ventoyImage: ByteArray by lazy { TestBootAssets.read("ventoy/ventoy.disk.img") }

    @Test
    fun `detects ventoy on MBR disk written by installer`() {
        val driver = installToMemoryDisk(useGpt = false)
        val report = DriveInspector(driver).inspect(ventoyImage)

        assertEquals(PartitionStyle.MBR, report.partitionStyle)
        assertTrue(report.ventoyDetected)
        assertNotNull(report.ventoyVersion)
        assertEquals(report.bundledVersion, report.ventoyVersion)
        assertTrue(report.ventoyVersion!!.matches(VERSION_SHAPE))
        assertFalse(report.updateAvailable)
        assertFalse(report.gptRecommended)
        assertTrue(report.notes.contains(DriveNote.UP_TO_DATE))

        val layout = report.ventoyLayout
        assertNotNull(layout)
        assertEquals(VentoyConstants.VENTOY_SECTOR_NUM.toLong(), layout!!.efiSectorCount)
        assertEquals(VentoyConstants.PART1_START_SECTOR, layout.dataStartSector)
    }

    @Test
    fun `detects ventoy on GPT disk written by installer`() {
        val driver = installToMemoryDisk(useGpt = true)
        val report = DriveInspector(driver).inspect(ventoyImage)

        assertEquals(PartitionStyle.GPT, report.partitionStyle)
        assertTrue(report.ventoyDetected)
        assertEquals(report.bundledVersion, report.ventoyVersion)
        assertFalse(report.updateAvailable)
        assertTrue(report.notes.contains(DriveNote.UP_TO_DATE))

        val layout = report.ventoyLayout
        assertNotNull(layout)
        assertEquals(VentoyConstants.VENTOY_SECTOR_NUM.toLong(), layout!!.efiSectorCount)
        assertEquals(VentoyConstants.PART1_START_SECTOR, layout.dataStartSector)
    }

    @Test
    fun `drive inspection works without a verified local package and offers no version comparison`() {
        val report = DriveInspector(installToMemoryDisk(useGpt = true)).inspect(null)
        assertTrue(report.ventoyDetected)
        assertNotNull(report.ventoyVersion)
        assertNull(report.bundledVersion)
        assertFalse(report.updateAvailable)
        assertFalse(report.notes.any { it in listOf(DriveNote.UP_TO_DATE, DriveNote.NEWER_THAN_BUNDLED) })
    }

    @Test
    fun `blank disk reports no partition table`() {
        val driver = MemoryBlockDeviceDriver(DISK_BYTES, VentoyConstants.SECTOR_SIZE)
        val report = DriveInspector(driver).inspect(ventoyImage)

        assertEquals(PartitionStyle.NONE, report.partitionStyle)
        assertFalse(report.ventoyDetected)
        assertNull(report.ventoyVersion)
        assertTrue(report.notes.contains(DriveNote.DISK_EMPTY))
    }

    @Test
    fun `plain MBR disk is not reported as ventoy`() {
        val driver = MemoryBlockDeviceDriver(DISK_BYTES, VentoyConstants.SECTOR_SIZE)
        val mbr = ByteArray(512)
        mbr[446 + 4] = VentoyConstants.MBR_PART1_TYPE_EXFAT_NTFS.toByte()
        writeLeInt(mbr, 446 + 8, 2048)
        writeLeInt(mbr, 446 + 12, 100000)
        mbr[510] = VentoyConstants.MBR_SIGNATURE_55
        mbr[511] = VentoyConstants.MBR_SIGNATURE_AA
        System.arraycopy(mbr, 0, driver.backingBuffer, 0, mbr.size)

        val report = DriveInspector(driver).inspect(ventoyImage)

        assertEquals(PartitionStyle.MBR, report.partitionStyle)
        assertFalse(report.ventoyDetected)
        assertNull(report.ventoyLayout)
        assertTrue(report.notes.contains(DriveNote.NOT_VENTOY))
    }

    @Test
    fun `older on-disk version is flagged as update available`() {
        val driver = installToMemoryDisk(useGpt = false)
        val imageVersion = DriveInspector.readBundledVentoyVersion(ventoyImage)
        assertNotNull(imageVersion)
        val olderVersion = imageVersion!!.map { ch -> if (ch == '.') '.' else '0' }.joinToString("")
        patchOnDiskVersion(driver, imageVersion, olderVersion)

        val report = DriveInspector(driver).inspect(ventoyImage)

        assertEquals(olderVersion, report.ventoyVersion)
        assertTrue(report.updateAvailable)
        assertTrue(report.notes.contains(DriveNote.UPDATE_AVAILABLE))
    }

    @Test
    fun `newer on-disk version is distinguished from matching image version`() {
        val driver = installToMemoryDisk(useGpt = false)
        val imageVersion = DriveInspector.readBundledVentoyVersion(ventoyImage)!!
        val newerVersion = imageVersion.map { ch -> if (ch == '.') '.' else '9' }.joinToString("")
        assertTrue(DriveInspector.compareVersions(newerVersion, imageVersion) > 0)
        patchOnDiskVersion(driver, imageVersion, newerVersion)

        val report = DriveInspector(driver).inspect(ventoyImage)

        assertEquals(newerVersion, report.ventoyVersion)
        assertFalse(report.updateAvailable)
        assertTrue(report.notes.contains(DriveNote.NEWER_THAN_BUNDLED))
        assertFalse(report.notes.contains(DriveNote.UP_TO_DATE))
        assertFalse(report.notes.contains(DriveNote.UPDATE_AVAILABLE))
    }

    @Test
    fun `gpt recommended beyond MBR addressable capacity`() {
        assertFalse(DriveInspector.isGptRecommended(0L))
        val twoTiB = 2L * 1024 * 1024 * 1024 * 1024
        assertFalse(DriveInspector.isGptRecommended(twoTiB - 512L))
        assertFalse(DriveInspector.isGptRecommended(twoTiB))
        assertTrue(DriveInspector.isGptRecommended(twoTiB + 512L))
    }

    @Test
    fun `version comparison handles dotted numbers`() {
        assertTrue(DriveInspector.compareVersions("1.0.99", "1.1.0") < 0)
        assertEquals(0, DriveInspector.compareVersions("1.1.17", "1.1.17"))
        assertTrue(DriveInspector.compareVersions("1.2", "1.1.17") > 0)
        assertTrue(DriveInspector.compareVersions("1.1.17", "1.1.17.1") < 0)
    }

    @Test
    fun `reads ventoy version from image`() {
        val version = DriveInspector.readBundledVentoyVersion(ventoyImage)
        assertNotNull(version)
        assertTrue(version!!.matches(VERSION_SHAPE))
    }

    private fun installToMemoryDisk(useGpt: Boolean): MemoryBlockDeviceDriver {
        val driver = MemoryBlockDeviceDriver(DISK_BYTES, VentoyConstants.SECTOR_SIZE)
        VentoyInstaller(driver).install(
            bootImg = TestBootAssets.read("boot/boot.img"),
            coreImg = TestBootAssets.read("boot/core.img"),
            ventoyDiskImg = ventoyImage,
            useGpt = useGpt,
        )
        return driver
    }

    /** Rewrites the on-disk grub.cfg version in place; both versions must have equal length. */
    private fun patchOnDiskVersion(
        driver: MemoryBlockDeviceDriver,
        currentVersion: String,
        newVersion: String,
    ) {
        require(currentVersion.length == newVersion.length) {
            "Versions must have equal length for in-place patching"
        }
        val needle = "set VENTOY_VERSION=\"$currentVersion\"".toByteArray(Charsets.US_ASCII)
        val replacement = "set VENTOY_VERSION=\"$newVersion\"".toByteArray(Charsets.US_ASCII)
        val index = indexOf(driver.backingBuffer, needle)
        assertTrue(index >= 0, "grub.cfg version line not found on disk image")
        System.arraycopy(replacement, 0, driver.backingBuffer, index, replacement.size)
    }

    private fun indexOf(haystack: ByteArray, needle: ByteArray): Int {
        val last = haystack.size - needle.size
        for (index in 0..last) {
            var matched = true
            for (offset in needle.indices) {
                if (haystack[index + offset] != needle[offset]) {
                    matched = false
                    break
                }
            }
            if (matched) return index
        }
        return -1
    }

    private fun writeLeInt(target: ByteArray, offset: Int, value: Int) {
        target[offset] = (value and 0xFF).toByte()
        target[offset + 1] = (value ushr 8 and 0xFF).toByte()
        target[offset + 2] = (value ushr 16 and 0xFF).toByte()
        target[offset + 3] = (value ushr 24 and 0xFF).toByte()
    }

    private companion object {
        const val DISK_BYTES = 64L * 1024 * 1024
        val VERSION_SHAPE = Regex("""\d+\.\d+\.\d+""")
    }
}
