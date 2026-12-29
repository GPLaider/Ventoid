package com.ventoid.app.installer

import com.ventoid.app.MemoryBlockDeviceDriver
import com.ventoid.app.TestBootAssets
import com.ventoid.app.inspect.DriveInspector
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.io.File

class QemuDiskImageTest {

    @Test
    fun `create bootable disk image from test assets`() {
        val outputPath = System.getProperty("ventoid.qemu.image", "") ?: ""
        assumeTrue(outputPath.isNotBlank(), "Set -PventoidQemuImage to generate the QEMU disk image")
        TestBootAssets.requireBootableAssets()

        val driver = MemoryBlockDeviceDriver(64L * 1024 * 1024, VentoyConstants.SECTOR_SIZE)
        VentoyInstaller(driver).install(
            bootImg = TestBootAssets.read("boot/boot.img"),
            coreImg = TestBootAssets.read("boot/core.img"),
            ventoyDiskImg = TestBootAssets.read("ventoy/ventoy.disk.img"),
            useGpt = false,
        )

        val output = File(outputPath).absoluteFile
        output.parentFile?.mkdirs()
        output.writeBytes(driver.backingBuffer)

        assertEquals(64L * 1024 * 1024, output.length())
        assertEquals(VentoyConstants.MBR_SIGNATURE_55, driver.backingBuffer[510])
        assertEquals(VentoyConstants.MBR_SIGNATURE_AA, driver.backingBuffer[511])
        assertEquals(0x80.toByte(), driver.backingBuffer[446])
        assertEquals(VentoyConstants.MBR_PART2_TYPE_EFI.toByte(), driver.backingBuffer[466])
    }

    @Test
    fun `create bootable GPT disk image from test assets`() {
        val outputPath = System.getProperty("ventoid.qemu.image.gpt", "") ?: ""
        assumeTrue(outputPath.isNotBlank(), "Set -PventoidQemuImageGpt to generate the GPT QEMU disk image")
        TestBootAssets.requireBootableAssets()

        val driver = MemoryBlockDeviceDriver(64L * 1024 * 1024, VentoyConstants.SECTOR_SIZE)
        VentoyInstaller(driver).install(
            bootImg = TestBootAssets.read("boot/boot.img"),
            coreImg = TestBootAssets.read("boot/core.img"),
            ventoyDiskImg = TestBootAssets.read("ventoy/ventoy.disk.img"),
            useGpt = true,
        )

        val output = File(outputPath).absoluteFile
        output.parentFile?.mkdirs()
        output.writeBytes(driver.backingBuffer)

        assertEquals(64L * 1024 * 1024, output.length())
        assertEquals(VentoyConstants.GPT_PROTECTIVE_MBR_TYPE.toByte(), driver.backingBuffer[450])
        assertEquals(VentoyConstants.MBR_SIGNATURE_55, driver.backingBuffer[510])
        assertEquals(VentoyConstants.MBR_SIGNATURE_AA, driver.backingBuffer[511])
        assertEquals("EFI PART", String(driver.backingBuffer.copyOfRange(512, 520)))
        // GRUB kernel_sector must point at the GPT core image offset (LBA 34).
        assertEquals(
            VentoyConstants.CORE_IMG_OFFSET_SECTOR_GPT,
            driver.backingBuffer[VentoyConstants.BOOT_IMG_KERNEL_SECTOR_OFFSET].toLong() and 0xFF,
        )
        // GRUB diskboot block list must point at the sector after diskboot (LBA 35).
        assertEquals(
            VentoyConstants.CORE_IMG_OFFSET_SECTOR_GPT + 1,
            driver.backingBuffer[34 * 512 + VentoyConstants.CORE_IMG_BLOCKLIST_OFFSET].toLong() and 0xFF,
        )
    }

    @Test
    fun `create updated MBR disk image from test assets`() {
        val outputPath = System.getProperty("ventoid.qemu.image.updated", "") ?: ""
        assumeTrue(outputPath.isNotBlank(), "Set -PventoidQemuImageUpdated to generate the updated QEMU disk image")
        TestBootAssets.requireBootableAssets()

        val ventoyImage = TestBootAssets.read("ventoy/ventoy.disk.img")
        val driver = MemoryBlockDeviceDriver(64L * 1024 * 1024, VentoyConstants.SECTOR_SIZE)
        val previousVersion = installPreviousVersion(driver, useGpt = false, ventoyImage)
        val marker = writeDataMarker(driver)
        val result = VentoyUpdater(driver).update(
            bootImg = TestBootAssets.read("boot/boot.img"),
            coreImg = TestBootAssets.read("boot/core.img"),
            ventoyDiskImg = ventoyImage,
        )

        val output = File(outputPath).absoluteFile
        output.parentFile?.mkdirs()
        output.writeBytes(driver.backingBuffer)

        assertEquals(64L * 1024 * 1024, output.length())
        assertEquals(DriveInspector.readBundledVentoyVersion(ventoyImage), result.installedVersion)
        assertEquals(previousVersion, result.previousVersion)
        assertArrayEquals(marker, driver.backingBuffer.copyOfRange(DATA_MARKER_OFFSET, DATA_MARKER_OFFSET + marker.size))
        assertEquals(VentoyConstants.MBR_SIGNATURE_55, driver.backingBuffer[510])
        assertEquals(VentoyConstants.MBR_SIGNATURE_AA, driver.backingBuffer[511])
        assertEquals(0x80.toByte(), driver.backingBuffer[446])
    }

    @Test
    fun `create updated GPT disk image from test assets`() {
        val outputPath = System.getProperty("ventoid.qemu.image.updated.gpt", "") ?: ""
        assumeTrue(outputPath.isNotBlank(), "Set -PventoidQemuImageUpdatedGpt to generate the updated GPT QEMU disk image")
        TestBootAssets.requireBootableAssets()

        val ventoyImage = TestBootAssets.read("ventoy/ventoy.disk.img")
        val driver = MemoryBlockDeviceDriver(64L * 1024 * 1024, VentoyConstants.SECTOR_SIZE)
        val previousVersion = installPreviousVersion(driver, useGpt = true, ventoyImage)
        val marker = writeDataMarker(driver)
        // Simulate a disk written before the GPT legacy-BIOS boot fix.
        driver.backingBuffer[VentoyConstants.BOOT_IMG_KERNEL_SECTOR_OFFSET] = 1
        driver.backingBuffer[34 * 512 + VentoyConstants.CORE_IMG_BLOCKLIST_OFFSET] = 1

        val result = VentoyUpdater(driver).update(
            bootImg = TestBootAssets.read("boot/boot.img"),
            coreImg = TestBootAssets.read("boot/core.img"),
            ventoyDiskImg = ventoyImage,
        )

        val output = File(outputPath).absoluteFile
        output.parentFile?.mkdirs()
        output.writeBytes(driver.backingBuffer)

        assertEquals(64L * 1024 * 1024, output.length())
        assertEquals(DriveInspector.readBundledVentoyVersion(ventoyImage), result.installedVersion)
        assertEquals(previousVersion, result.previousVersion)
        assertArrayEquals(marker, driver.backingBuffer.copyOfRange(DATA_MARKER_OFFSET, DATA_MARKER_OFFSET + marker.size))
        assertEquals(
            VentoyConstants.CORE_IMG_OFFSET_SECTOR_GPT,
            driver.backingBuffer[VentoyConstants.BOOT_IMG_KERNEL_SECTOR_OFFSET].toLong() and 0xFF,
        )
        assertEquals(
            VentoyConstants.CORE_IMG_OFFSET_SECTOR_GPT + 1,
            driver.backingBuffer[34 * 512 + VentoyConstants.CORE_IMG_BLOCKLIST_OFFSET].toLong() and 0xFF,
        )
    }

    private fun installPreviousVersion(
        driver: MemoryBlockDeviceDriver,
        useGpt: Boolean,
        ventoyImage: ByteArray,
    ): String {
        val previousAssets = System.getProperty("ventoid.qemu.previous.assets", "").orEmpty()
        val previousImage = if (previousAssets.isBlank()) {
            patchedOlderImage(ventoyImage)
        } else {
            File(previousAssets, "ventoy.disk.img").readBytes()
        }
        val previousVersion = DriveInspector.readBundledVentoyVersion(previousImage)
            ?: error("previous Ventoy version unreadable")
        val targetVersion = DriveInspector.readBundledVentoyVersion(ventoyImage)
            ?: error("test Ventoy version unreadable")
        assertTrue(DriveInspector.compareVersions(previousVersion, targetVersion) < 0)
        VentoyInstaller(driver).install(
            bootImg = if (previousAssets.isBlank()) TestBootAssets.read("boot/boot.img") else File(previousAssets, "boot.img").readBytes(),
            coreImg = if (previousAssets.isBlank()) TestBootAssets.read("boot/core.img") else File(previousAssets, "core.img").readBytes(),
            ventoyDiskImg = previousImage,
            useGpt = useGpt,
        )
        assertEquals(previousVersion, DriveInspector(driver).inspect(ventoyImage).ventoyVersion)
        return previousVersion
    }

    private fun writeDataMarker(driver: MemoryBlockDeviceDriver): ByteArray {
        val marker = ByteArray(2048) { (it % 251).toByte() }
        marker.copyInto(driver.backingBuffer, DATA_MARKER_OFFSET)
        return marker
    }

    private fun patchedOlderImage(ventoyImage: ByteArray): ByteArray {
        val currentVersion = DriveInspector.readBundledVentoyVersion(ventoyImage)
            ?: error("test Ventoy version unreadable")
        val image = ventoyImage.copyOf()
        val needle = "set VENTOY_VERSION=\"$currentVersion\"".toByteArray(Charsets.US_ASCII)
        val replacement = "set VENTOY_VERSION=\"${olderVersionString(currentVersion)}\"".toByteArray(Charsets.US_ASCII)
        val index = indexOf(image, needle)
        require(index >= 0) { "version line not found in test image" }
        System.arraycopy(replacement, 0, image, index, replacement.size)
        return image
    }

    private fun olderVersionString(version: String): String {
        return version.map { ch -> if (ch == '.') '.' else '0' }.joinToString("")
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

    private companion object {
        const val DATA_MARKER_OFFSET = 8192 * VentoyConstants.SECTOR_SIZE
    }
}
