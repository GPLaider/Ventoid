package com.ventoid.app.installer

import com.ventoid.app.MemoryBlockDeviceDriver
import com.ventoid.app.TestBootAssets
import com.ventoid.app.inspect.DriveInspector
import com.ventoid.app.inspect.PartitionStyle
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.IOException

class VentoyUpdaterTest {

    private val targetImage: ByteArray by lazy { TestBootAssets.read("ventoy/ventoy.disk.img") }
    private val targetVersion: String by lazy {
        DriveInspector.readBundledVentoyVersion(targetImage) ?: error("test Ventoy version unreadable")
    }

    @Test
    fun `update refreshes older MBR install and preserves user regions`() {
        val older = olderVersion()
        val driver = installToMemoryDisk(useGpt = false, version = older)
        val marker = writeMarker(driver, MARKER_SECTOR)
        val partitionTable = driver.backingBuffer.copyOfRange(446, 512)
        val diskUuid = driver.backingBuffer.copyOfRange(384, 400)
        val reservedTail = writePattern(driver, VentoyUpdater.RESERVED_TAIL_SECTOR, 8)
        val bootImg = TestBootAssets.read("boot/boot.img")

        val result = VentoyUpdater(driver).update(bootImg, TestBootAssets.read("boot/core.img"), targetImage)

        assertEquals(PartitionStyle.MBR, result.partitionStyle)
        assertEquals(older, result.previousVersion)
        assertEquals(targetVersion, result.installedVersion)
        assertFalse(result.wasAlreadyCurrent)

        // Data partition marker, partition table, disk UUID, and reserved tail survive.
        assertArrayEquals(marker, driver.backingBuffer.copyOfRange(MARKER_OFFSET, MARKER_OFFSET + marker.size))
        assertArrayEquals(partitionTable, driver.backingBuffer.copyOfRange(446, 512))
        assertArrayEquals(diskUuid, driver.backingBuffer.copyOfRange(384, 400))
        assertArrayEquals(
            reservedTail,
            driver.backingBuffer.copyOfRange(RESERVED_OFFSET, RESERVED_OFFSET + reservedTail.size),
        )
        // Boot code was refreshed from the new boot.img.
        assertArrayEquals(
            bootImg.copyOfRange(0, VentoyUpdater.BOOT_CODE_BYTES),
            driver.backingBuffer.copyOfRange(0, VentoyUpdater.BOOT_CODE_BYTES),
        )
        // The drive now reports the target version.
        val report = DriveInspector(driver).inspect(targetImage)
        assertEquals(targetVersion, report.ventoyVersion)
        assertFalse(report.updateAvailable)
    }

    @Test
    fun `update refreshes GPT install and repairs GRUB pointers`() {
        val older = olderVersion()
        val driver = installToMemoryDisk(useGpt = true, version = older)
        val marker = writeMarker(driver, MARKER_SECTOR)
        // Simulate a disk written before the GPT BIOS boot fix.
        driver.backingBuffer[VentoyConstants.BOOT_IMG_KERNEL_SECTOR_OFFSET] = 1
        driver.backingBuffer[34 * 512 + VentoyConstants.CORE_IMG_BLOCKLIST_OFFSET] = 1
        val gptStructures = driver.backingBuffer.copyOfRange(512, 34 * 512)

        val result = VentoyUpdater(driver).update(
            TestBootAssets.read("boot/boot.img"),
            TestBootAssets.read("boot/core.img"),
            targetImage,
        )

        assertEquals(PartitionStyle.GPT, result.partitionStyle)
        assertEquals(older, result.previousVersion)
        assertEquals(targetVersion, result.installedVersion)

        // kernel_sector and the diskboot block list point at the GPT core image again.
        assertEquals(
            VentoyConstants.CORE_IMG_OFFSET_SECTOR_GPT,
            readLeLong(driver.backingBuffer, VentoyConstants.BOOT_IMG_KERNEL_SECTOR_OFFSET),
        )
        assertEquals(
            VentoyConstants.CORE_IMG_OFFSET_SECTOR_GPT + 1,
            readLeLong(driver.backingBuffer, 34 * 512 + VentoyConstants.CORE_IMG_BLOCKLIST_OFFSET),
        )
        // GPT header and entries were not rewritten.
        assertArrayEquals(gptStructures, driver.backingBuffer.copyOfRange(512, 34 * 512))
        assertArrayEquals(marker, driver.backingBuffer.copyOfRange(MARKER_OFFSET, MARKER_OFFSET + marker.size))

        val report = DriveInspector(driver).inspect(targetImage)
        assertEquals(targetVersion, report.ventoyVersion)
    }

    @Test
    fun `update rejects non ventoy disk without writing`() {
        val driver = MemoryBlockDeviceDriver(DISK_BYTES, VentoyConstants.SECTOR_SIZE)
        assertThrows<IOException> {
            VentoyUpdater(driver).update(
                TestBootAssets.read("boot/boot.img"),
                TestBootAssets.read("boot/core.img"),
                targetImage,
            )
        }
        assertTrue(driver.backingBuffer.copyOfRange(0, 512).all { it.toInt() == 0 })
    }

    @Test
    fun `update on current install repairs in place`() {
        val driver = installToMemoryDisk(useGpt = false, version = null)
        val marker = writeMarker(driver, MARKER_SECTOR)

        val result = VentoyUpdater(driver).update(
            TestBootAssets.read("boot/boot.img"),
            TestBootAssets.read("boot/core.img"),
            targetImage,
        )

        assertTrue(result.wasAlreadyCurrent)
        assertEquals(targetVersion, result.installedVersion)
        assertArrayEquals(marker, driver.backingBuffer.copyOfRange(MARKER_OFFSET, MARKER_OFFSET + marker.size))
    }

    @Test
    fun `update rejects newer MBR install without writing`() {
        assertNewerVersionRejected(useGpt = false)
    }

    @Test
    fun `update rejects newer GPT install without writing`() {
        assertNewerVersionRejected(useGpt = true)
    }

    private fun assertNewerVersionRejected(useGpt: Boolean) {
        val newerVersion = targetVersion.map { ch -> if (ch == '.') '.' else '9' }.joinToString("")
        assertTrue(DriveInspector.compareVersions(newerVersion, targetVersion) > 0)
        val driver = installToMemoryDisk(useGpt, newerVersion)
        writeMarker(driver, MARKER_SECTOR)
        val before = driver.backingBuffer.copyOf()

        val error = assertThrows<IOException> {
            VentoyUpdater(driver).update(
                TestBootAssets.read("boot/boot.img"),
                TestBootAssets.read("boot/core.img"),
                targetImage,
            )
        }

        assertTrue(error.message!!.contains("newer than bundled"))
        assertTrue(error.message!!.contains(newerVersion))
        assertTrue(error.message!!.contains(targetVersion))
        assertArrayEquals(before, driver.backingBuffer)
    }

    @Test
    fun `rejects a changed target before writing any sectors and accepts the confirmed target`() {
        val driver = installToMemoryDisk(useGpt = true, version = olderVersion())
        val target = checkNotNull(UpdateTarget.from(DriveInspector(driver).inspect(targetImage)))
        val before = driver.backingBuffer.copyOf()
        val boot = TestBootAssets.read("boot/boot.img")
        val core = TestBootAssets.read("boot/core.img")
        for (stale in listOf(
            target.copy(capacity = target.capacity + 512),
            target.copy(style = PartitionStyle.MBR),
            target.copy(installed = targetVersion),
            target.copy(available = "9.9.9"),
            target.copy(layout = target.layout.copy(efiStartSector = target.layout.efiStartSector - 1)),
        )) {
            assertThrows<IOException> { VentoyUpdater(driver, stale).update(boot, core, targetImage) }
            assertArrayEquals(before, driver.backingBuffer)
        }
        val result = VentoyUpdater(driver, target).update(boot, core, targetImage)
        assertEquals(targetVersion, result.installedVersion)
    }

    @Test
    fun `undersized GPT EFI partition cannot cause writes beyond its boundary`() {
        val driver = installToMemoryDisk(useGpt = true, version = null)
        val report = DriveInspector(driver).inspect(targetImage)
        val layout = checkNotNull(report.ventoyLayout)
        // Second GPT partition entry. Shorten its declared length by one sector.
        java.nio.ByteBuffer.wrap(driver.backingBuffer).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            .putLong(2 * 512 + 128 + 40, layout.efiStartSector + layout.efiSectorCount - 2)
        val before = driver.backingBuffer.copyOf()
        val actual = DriveInspector(driver).inspect(targetImage)
        assertEquals(layout.efiSectorCount - 1, actual.ventoyLayout?.efiSectorCount)
        assertFalse(UpdateTarget.safeWriteRegions(actual))
        assertThrows<IOException> {
            VentoyUpdater(driver).update(
                TestBootAssets.read("boot/boot.img"), TestBootAssets.read("boot/core.img"), targetImage,
            )
        }
        assertArrayEquals(before, driver.backingBuffer)
    }

    @Test
    fun `overlapping MBR data and EFI partitions are rejected before any write`() {
        val driver = installToMemoryDisk(useGpt = false, version = null)
        val table = java.nio.ByteBuffer.wrap(driver.backingBuffer).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        table.putInt(446 + 12, table.getInt(446 + 12) + 1)
        val before = driver.backingBuffer.copyOf()
        assertFalse(UpdateTarget.safeWriteRegions(DriveInspector(driver).inspect(targetImage)))
        assertThrows<IOException> {
            VentoyUpdater(driver).update(
                TestBootAssets.read("boot/boot.img"), TestBootAssets.read("boot/core.img"), targetImage,
            )
        }
        assertArrayEquals(before, driver.backingBuffer)
    }

    @Test
    fun `a third partition cannot be overwritten by an MBR or GPT update`() {
        for (gpt in listOf(false, true)) {
            val driver = installToMemoryDisk(useGpt = gpt, version = null)
            val efiStart = checkNotNull(DriveInspector(driver).inspect(targetImage).ventoyLayout).efiStartSector
            val table = java.nio.ByteBuffer.wrap(driver.backingBuffer).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            for (start in listOf(128L, efiStart + 16L)) {
                if (gpt) {
                    val offset = 2 * 512 + 2 * 128
                    table.put(offset, 1)
                    table.putLong(offset + 32, start)
                    table.putLong(offset + 40, start + 7)
                } else {
                    val offset = 446 + 2 * 16
                    table.put(offset + 4, 0x83.toByte())
                    table.putInt(offset + 8, start.toInt())
                    table.putInt(offset + 12, 8)
                }
                assertUnsafeAndUnchanged(driver)
            }
        }
    }

    @Test
    fun `a data partition and generic 32 MiB ESP do not identify an MBR Ventoy disk`() {
        val driver = installToMemoryDisk(useGpt = false, version = null)
        val efi = checkNotNull(DriveInspector(driver).inspect(targetImage).ventoyLayout).efiStartSector
        // Keep a valid FAT16 volume, including GRUB, but remove the Ventoy label.
        val start = (efi * 512).toInt()
        val rootLabel = indexOf(targetImage, "VTOYEFI    \u0008".toByteArray(Charsets.US_ASCII))
        assertTrue(rootLabel > 0)
        for (offset in listOf(43, rootLabel)) {
            "SYSTEM     ".toByteArray(Charsets.US_ASCII).copyInto(driver.backingBuffer, start + offset)
        }
        assertNotVentoyAndUnchanged(driver)

        // An unformatted 0xEF partition is insufficient with or without a data partition.
        driver.backingBuffer.fill(0, start, start + 512)
        assertNotVentoyAndUnchanged(driver)
        driver.backingBuffer.fill(0, 446, 462)
        assertNotVentoyAndUnchanged(driver)
    }

    private fun assertNotVentoyAndUnchanged(driver: MemoryBlockDeviceDriver) {
        val before = driver.backingBuffer.copyOf()
        assertThrows<IOException> {
            VentoyUpdater(driver).update(
                TestBootAssets.read("boot/boot.img"), TestBootAssets.read("boot/core.img"), targetImage,
            )
        }
        assertArrayEquals(before, driver.backingBuffer)
        assertFalse(DriveInspector(driver).inspect(targetImage).ventoyDetected)
    }

    @Test
    fun `a GPT backup declared inside VTOYEFI prevents updating the drive`() {
        val driver = installToMemoryDisk(useGpt = true, version = null)
        val efi = checkNotNull(DriveInspector(driver).inspect(targetImage).ventoyLayout).efiStartSector
        val table = java.nio.ByteBuffer.wrap(driver.backingBuffer).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        table.putLong(512 + 32, efi + 48)
        assertUnsafeAndUnchanged(driver)
    }

    @Test
    fun `a GPT partition outside the declared usable range prevents an update`() {
        val driver = installToMemoryDisk(useGpt = true, version = null)
        val efi = checkNotNull(DriveInspector(driver).inspect(targetImage).ventoyLayout).efiStartSector
        val table = java.nio.ByteBuffer.wrap(driver.backingBuffer).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        table.putLong(512 + 48, efi + VentoyConstants.VENTOY_SECTOR_NUM - 2)
        assertUnsafeAndUnchanged(driver)
    }

    @Test
    fun `a labelled MBR volume without a readable version requires a data partition for repair`() {
        val driver = installToMemoryDisk(useGpt = false, version = null)
        val version = "set VENTOY_VERSION=\"$targetVersion\"".toByteArray(Charsets.US_ASCII)
        val offset = indexOf(driver.backingBuffer, version)
        assertTrue(offset >= 0)
        driver.backingBuffer.fill(0, offset, offset + version.size)
        val report = DriveInspector(driver).inspect(targetImage)
        assertTrue(report.ventoyDetected)
        assertNull(report.ventoyVersion)
        assertTrue(UpdateTarget.safeWriteRegions(report))
        assertNull(UpdateTarget.from(report))

        driver.backingBuffer.fill(0, 446, 462)
        assertUnsafeAndUnchanged(driver)
    }

    @Test
    fun `a partition after VTOYEFI in reserved space stays intact`() {
        val driver = installToMemoryDisk(useGpt = false, version = null, reserve = 8192)
        val table = java.nio.ByteBuffer.wrap(driver.backingBuffer).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        val offset = 446 + 2 * 16
        val start = driver.blocks - 8192
        table.put(offset + 4, 0x83.toByte())
        table.putInt(offset + 8, start.toInt())
        table.putInt(offset + 12, 8192)
        val marker = writeMarker(driver, start)
        val confirmed = checkNotNull(UpdateTarget.from(DriveInspector(driver).inspect(targetImage)))
        VentoyUpdater(driver, confirmed).update(
            TestBootAssets.read("boot/boot.img"), TestBootAssets.read("boot/core.img"), targetImage,
        )
        assertArrayEquals(marker, driver.backingBuffer.copyOfRange((start * 512).toInt(), (start * 512).toInt() + marker.size))
    }

    @Test
    fun `a GPT array spanning the core image makes the drive read only`() {
        val driver = installToMemoryDisk(useGpt = true, version = null)
        val table = java.nio.ByteBuffer.wrap(driver.backingBuffer).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        table.putInt(512 + 80, 132) // 33 sectors from LBA 2 occupy the first core sector.
        assertUnsafeAndUnchanged(driver)
    }

    private fun assertUnsafeAndUnchanged(driver: MemoryBlockDeviceDriver) {
        val before = driver.backingBuffer.copyOf()
        val inspected = DriveInspector(driver).inspect(targetImage)
        assertTrue(inspected.ventoyDetected)
        assertFalse(UpdateTarget.safeWriteRegions(inspected))
        assertNull(UpdateTarget.from(inspected))
        assertThrows<IOException> {
            VentoyUpdater(driver).update(
                TestBootAssets.read("boot/boot.img"), TestBootAssets.read("boot/core.img"), targetImage,
            )
        }
        assertArrayEquals(before, driver.backingBuffer)
    }

    private fun installToMemoryDisk(useGpt: Boolean, version: String?, reserve: Long = 0): MemoryBlockDeviceDriver {
        val driver = MemoryBlockDeviceDriver(DISK_BYTES, VentoyConstants.SECTOR_SIZE)
        val image = if (version == null) targetImage else patchedTargetImage(version)
        VentoyInstaller(driver).install(
            bootImg = TestBootAssets.read("boot/boot.img"),
            coreImg = TestBootAssets.read("boot/core.img"),
            ventoyDiskImg = image,
            useGpt = useGpt,
            reserveSectors = reserve,
        )
        return driver
    }

    /** Same-length version string that sorts older than the target one, e.g. 1.1.19 -> 0.0.00. */
    private fun olderVersion(): String {
        return targetVersion.map { ch -> if (ch == '.') '.' else '0' }.joinToString("")
    }

    private fun patchedTargetImage(newVersion: String): ByteArray {
        val image = targetImage.copyOf()
        val needle = "set VENTOY_VERSION=\"$targetVersion\"".toByteArray(Charsets.US_ASCII)
        val replacement = "set VENTOY_VERSION=\"$newVersion\"".toByteArray(Charsets.US_ASCII)
        require(needle.size == replacement.size) { "version length mismatch" }
        val index = indexOf(image, needle)
        require(index >= 0) { "version line not found in test image" }
        System.arraycopy(replacement, 0, image, index, replacement.size)
        return image
    }

    private fun writeMarker(driver: MemoryBlockDeviceDriver, sector: Long): ByteArray {
        return writePattern(driver, sector, 4)
    }

    private fun writePattern(driver: MemoryBlockDeviceDriver, sector: Long, sectorCount: Int): ByteArray {
        val pattern = ByteArray(sectorCount * 512) { index -> (index % 251).toByte() }
        System.arraycopy(pattern, 0, driver.backingBuffer, (sector * 512).toInt(), pattern.size)
        return pattern
    }

    private fun readLeLong(bytes: ByteArray, offset: Int): Long {
        var value = 0L
        for (index in 0 until 8) {
            value = value or ((bytes[offset + index].toLong() and 0xFF) shl (index * 8))
        }
        return value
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
        const val DISK_BYTES = 64L * 1024 * 1024
        const val MARKER_SECTOR = 10240L
        val MARKER_OFFSET = (MARKER_SECTOR * 512).toInt()
        val RESERVED_OFFSET = (VentoyUpdater.RESERVED_TAIL_SECTOR * 512).toInt()
    }
}
