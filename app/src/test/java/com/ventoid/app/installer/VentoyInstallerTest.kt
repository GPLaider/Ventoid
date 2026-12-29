package com.ventoid.app.installer

import com.ventoid.app.MemoryBlockDeviceDriver
import com.ventoid.app.usb.BlockDeviceDriver
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.nio.ByteBuffer

class VentoyInstallerTest {

    @Test
    fun `calculateLayout part1 starts at 2048`() {
        val driver = MemoryBlockDeviceDriver(256L * 1024 * 1024, 512) // 256MB
        val installer = VentoyInstaller(driver)
        val layout = installer.calculateLayout(driver.blocks, useGpt = false)
        assertEquals(VentoyConstants.PART1_START_SECTOR, layout.part1StartSector)
    }

    @Test
    fun `calculateLayout part2 is exactly 65536 sectors`() {
        val driver = MemoryBlockDeviceDriver(256L * 1024 * 1024, 512)
        val installer = VentoyInstaller(driver)
        val layout = installer.calculateLayout(driver.blocks, useGpt = false)
        assertEquals(65536L, layout.part2SectorCount)
        assertEquals(layout.part2EndSector - layout.part2StartSector + 1, layout.part2SectorCount)
    }

    @Test
    fun `calculateLayout part2 start is 4KB aligned`() {
        val driver = MemoryBlockDeviceDriver(256L * 1024 * 1024, 512)
        val installer = VentoyInstaller(driver)
        val layout = installer.calculateLayout(driver.blocks, useGpt = false)
        assertEquals(0L, layout.part2StartSector % VentoyConstants.ALIGNMENT_SECTORS)
    }

    @Test
    fun `calculateLayout part2 is at end of disk`() {
        val driver = MemoryBlockDeviceDriver(256L * 1024 * 1024, 512)
        val blocks = driver.blocks
        val installer = VentoyInstaller(driver)
        val layout = installer.calculateLayout(blocks, useGpt = false)
        assertEquals(blocks - 1, layout.part2EndSector)
        assertEquals(layout.part2StartSector + 65536 - 1, layout.part2EndSector)
    }

    /** Ventoy Linux ventoy_lib.sh 동일 공식: part1_end = sector_num - 65536 - 1, part2_start = part1_end + 1, part2_start % 8 == 0 */
    @Test
    fun `calculateLayout matches Ventoy Linux ventoy_lib formula`() {
        val sectorNum = 500_000L
        val driver = MemoryBlockDeviceDriver(sectorNum * 512, 512)
        val installer = VentoyInstaller(driver)
        val layout = installer.calculateLayout(sectorNum, useGpt = false)
        var part1EndExpected = sectorNum - VentoyConstants.VENTOY_SECTOR_NUM - 1
        var part2StartExpected = part1EndExpected + 1
        val mod = (part2StartExpected % VentoyConstants.ALIGNMENT_SECTORS).toInt()
        if (mod != 0) {
            part1EndExpected -= mod
            part2StartExpected = part1EndExpected + 1
        }
        assertEquals(2048L, layout.part1StartSector)
        assertEquals(part1EndExpected, layout.part1EndSector)
        assertEquals(part2StartExpected, layout.part2StartSector)
        assertEquals(part2StartExpected + 65536 - 1, layout.part2EndSector)
        assertEquals(0L, layout.part2StartSector % VentoyConstants.ALIGNMENT_SECTORS)
    }

    @Test
    fun `calculateLayout with GPT reserves 34 sectors`() {
        val driver = MemoryBlockDeviceDriver(256L * 1024 * 1024, 512)
        val blocks = driver.blocks
        val installer = VentoyInstaller(driver)
        val layoutMbr = installer.calculateLayout(blocks, useGpt = false)
        val layoutGpt = installer.calculateLayout(blocks, useGpt = true)
        assertTrue(layoutGpt.part1EndSector <= layoutMbr.part1EndSector - 34)
        assertEquals(65536L, layoutGpt.part2SectorCount)
    }

    @Test
    fun `calculateLayout reserve sectors leaves requested space after EFI partition`() {
        val driver = MemoryBlockDeviceDriver(256L * 1024 * 1024, 512)
        val installer = VentoyInstaller(driver)
        val reserveSectors = 128L

        val layout = installer.calculateLayout(
            diskSectors = driver.blocks,
            useGpt = false,
            reserveSectors = reserveSectors,
        )

        val trailingSectors = driver.blocks - layout.part2EndSector - 1
        assertTrue(trailingSectors >= reserveSectors)
        assertTrue(trailingSectors < reserveSectors + VentoyConstants.ALIGNMENT_SECTORS)
        assertEquals(0L, layout.part2StartSector % VentoyConstants.ALIGNMENT_SECTORS)
        assertEquals(VentoyConstants.VENTOY_SECTOR_NUM.toLong(), layout.part2SectorCount)
    }

    @Test
    fun `calculateLayout 256GB disk with 150GiB reserve keeps EFI below 128GiB`() {
        val diskSectors = 256_000_000_000L / VentoyConstants.SECTOR_SIZE
        val reserveSectors = 150L * VentoyConstants.SECTORS_PER_GIB
        val legacyBiosLimitSectors = 128L * VentoyConstants.SECTORS_PER_GIB
        val driver = object : BlockDeviceDriver {
            override val blockSize = VentoyConstants.SECTOR_SIZE
            override val blocks = diskSectors
            override fun read(deviceOffset: Long, buffer: ByteBuffer) = error("not used")
            override fun write(deviceOffset: Long, buffer: ByteBuffer) = error("not used")
        }
        val installer = VentoyInstaller(driver)

        val layout = installer.calculateLayout(
            diskSectors = diskSectors,
            useGpt = false,
            reserveSectors = reserveSectors,
        )

        assertTrue(layout.part2EndSector < legacyBiosLimitSectors)
        assertTrue(diskSectors - layout.part2EndSector - 1 >= reserveSectors)
    }

    @Test
    fun `calculateLayout GPT reserve leaves space before backup metadata`() {
        val driver = MemoryBlockDeviceDriver(256L * 1024 * 1024, 512)
        val installer = VentoyInstaller(driver)
        val reserveSectors = 128L

        val layout = installer.calculateLayout(
            diskSectors = driver.blocks,
            useGpt = true,
            reserveSectors = reserveSectors,
        )

        val trailingSectors = driver.blocks - layout.part2EndSector - 1
        val expectedMinimumTrailing = reserveSectors + 34L
        assertTrue(trailingSectors >= expectedMinimumTrailing)
        assertTrue(trailingSectors < expectedMinimumTrailing + VentoyConstants.ALIGNMENT_SECTORS)
    }

    @Test
    fun `calculateLayout rejects negative reserve sectors`() {
        val driver = MemoryBlockDeviceDriver(256L * 1024 * 1024, 512)
        val installer = VentoyInstaller(driver)

        assertThrows<IllegalArgumentException> {
            installer.calculateLayout(
                diskSectors = driver.blocks,
                useGpt = false,
                reserveSectors = -1L,
            )
        }
    }

    @Test
    fun `calculateLayout rejects reserve that consumes the disk`() {
        val driver = MemoryBlockDeviceDriver(256L * 1024 * 1024, 512)
        val installer = VentoyInstaller(driver)

        assertThrows<IllegalArgumentException> {
            installer.calculateLayout(
                diskSectors = driver.blocks,
                useGpt = false,
                reserveSectors = driver.blocks,
            )
        }
    }

    @Test
    fun `calculateLayout rejects reserve that leaves too little space for exFAT metadata`() {
        val driver = MemoryBlockDeviceDriver(256L * 1024 * 1024, 512)
        val installer = VentoyInstaller(driver)

        assertThrows<IllegalArgumentException> {
            installer.calculateLayout(
                diskSectors = driver.blocks,
                useGpt = false,
                reserveSectors = driver.blocks - 67_840L,
            )
        }
    }

    @Test
    fun `calculateLayout fails when disk too small`() {
        val driver = MemoryBlockDeviceDriver(16L * 1024 * 1024, 512) // 16MB
        val installer = VentoyInstaller(driver)
        assertThrows<IllegalArgumentException> {
            installer.calculateLayout(driver.blocks, useGpt = false)
        }
    }

    @Test
    fun `buildMbr produces 512 bytes with 55 AA signature`() {
        val driver = MemoryBlockDeviceDriver(256L * 1024 * 1024, 512)
        val installer = VentoyInstaller(driver)
        val layout = installer.calculateLayout(driver.blocks, useGpt = false)
        val bootCode = ByteArray(512) { 0 }
        val mbr = installer.buildMbr(layout, bootCode)
        assertEquals(512, mbr.size)
        assertEquals(VentoyConstants.MBR_SIGNATURE_55, mbr[510])
        assertEquals(VentoyConstants.MBR_SIGNATURE_AA, mbr[511])
    }

    @Test
    fun `buildMbr partition 1 type 0x07 active 0x80`() {
        val driver = MemoryBlockDeviceDriver(256L * 1024 * 1024, 512)
        val installer = VentoyInstaller(driver)
        val layout = installer.calculateLayout(driver.blocks, useGpt = false)
        val bootCode = ByteArray(512)
        val mbr = installer.buildMbr(layout, bootCode)
        assertEquals(0x80.toByte(), mbr[446])
        assertEquals(VentoyConstants.MBR_PART1_TYPE_EXFAT_NTFS.toByte(), mbr[450])
        assertEquals(2048 and 0xFF, mbr[454].toInt() and 0xFF)
        assertEquals(2048 shr 8, mbr[455].toInt() and 0xFF)
    }

    @Test
    fun `buildMbr partition 2 type 0xEF`() {
        val driver = MemoryBlockDeviceDriver(256L * 1024 * 1024, 512)
        val installer = VentoyInstaller(driver)
        val layout = installer.calculateLayout(driver.blocks, useGpt = false)
        val bootCode = ByteArray(512)
        val mbr = installer.buildMbr(layout, bootCode)
        assertEquals(0x00, mbr[462].toInt() and 0xFF)
        assertEquals(VentoyConstants.MBR_PART2_TYPE_EFI.toByte(), mbr[466])
        val startLba = (mbr[470].toInt() and 0xFF) or
            ((mbr[471].toInt() and 0xFF) shl 8) or
            ((mbr[472].toInt() and 0xFF) shl 16) or
            ((mbr[473].toInt() and 0xFF) shl 24)
        assertEquals(layout.part2StartSector.toInt(), startLba)
        val sectorCount = (mbr[474].toInt() and 0xFF) or
            ((mbr[475].toInt() and 0xFF) shl 8) or
            ((mbr[476].toInt() and 0xFF) shl 16) or
            ((mbr[477].toInt() and 0xFF) shl 24)
        assertEquals(65536, sectorCount)
    }

    @Test
    fun `buildMbr accepts unsigned 32-bit LBAs on 2TB disk`() {
        val diskSectors = 4_000_797_360L
        val driver = object : BlockDeviceDriver {
            override val blockSize = 512
            override val blocks = diskSectors
            override fun read(deviceOffset: Long, buffer: ByteBuffer) = error("not used")
            override fun write(deviceOffset: Long, buffer: ByteBuffer) = error("not used")
        }
        val installer = VentoyInstaller(driver)
        val layout = installer.calculateLayout(diskSectors, useGpt = false)

        val mbr = installer.buildMbr(layout, ByteArray(512))

        assertEquals(layout.part1StartSector, readUnsignedLeInt(mbr, 454))
        assertEquals(layout.part1SectorCount, readUnsignedLeInt(mbr, 458))
        assertEquals(layout.part2StartSector, readUnsignedLeInt(mbr, 470))
        assertEquals(layout.part2SectorCount, readUnsignedLeInt(mbr, 474))
    }

    @Test
    fun `buildProtectiveMbr uses 0xEE partition type`() {
        val driver = MemoryBlockDeviceDriver(256L * 1024 * 1024, 512)
        val installer = VentoyInstaller(driver)

        val mbr = installer.buildProtectiveMbr(driver.blocks, ByteArray(512))

        assertEquals(VentoyConstants.GPT_PROTECTIVE_MBR_TYPE.toByte(), mbr[450])
        assertEquals(VentoyConstants.MBR_SIGNATURE_55, mbr[510])
        assertEquals(VentoyConstants.MBR_SIGNATURE_AA, mbr[511])
    }

    @Test
    fun `buildProtectiveMbr points the GRUB kernel sector at the GPT core offset`() {
        val driver = MemoryBlockDeviceDriver(256L * 1024 * 1024, 512)
        val installer = VentoyInstaller(driver)
        // Bundled boot.img ships kernel_sector = 1 (the MBR core offset).
        val bootCode = ByteArray(512)
        bootCode[VentoyConstants.BOOT_IMG_KERNEL_SECTOR_OFFSET] = 1

        val mbr = installer.buildProtectiveMbr(driver.blocks, bootCode)

        assertEquals(
            VentoyConstants.CORE_IMG_OFFSET_SECTOR_GPT,
            readLeLong(mbr, VentoyConstants.BOOT_IMG_KERNEL_SECTOR_OFFSET),
        )
    }

    @Test
    fun `buildMbr keeps the bundled GRUB kernel sector for the MBR core offset`() {
        val driver = MemoryBlockDeviceDriver(256L * 1024 * 1024, 512)
        val installer = VentoyInstaller(driver)
        val layout = installer.calculateLayout(driver.blocks, useGpt = false)
        val bootCode = ByteArray(512)
        bootCode[VentoyConstants.BOOT_IMG_KERNEL_SECTOR_OFFSET] = 1

        val mbr = installer.buildMbr(layout, bootCode)

        assertEquals(
            VentoyConstants.CORE_IMG_OFFSET_SECTOR_MBR,
            readLeLong(mbr, VentoyConstants.BOOT_IMG_KERNEL_SECTOR_OFFSET),
        )
    }

    @Test
    fun `buildGpt creates EFI PART headers`() {
        val driver = MemoryBlockDeviceDriver(256L * 1024 * 1024, 512)
        val installer = VentoyInstaller(driver)
        val layout = installer.calculateLayout(driver.blocks, useGpt = true)

        val gpt = installer.buildGpt(layout, driver.blocks, ByteArray(512))

        assertEquals("EFI PART", String(gpt.primaryHeader.copyOfRange(0, 8)))
        assertEquals("EFI PART", String(gpt.backupHeader.copyOfRange(0, 8)))
        assertEquals(128 * 128, gpt.primaryEntries.size)
    }

    @Test
    fun `buildGpt marks VTOYEFI as Microsoft Basic Data with no-automount like upstream`() {
        val driver = MemoryBlockDeviceDriver(256L * 1024 * 1024, 512)
        val installer = VentoyInstaller(driver)
        val layout = installer.calculateLayout(driver.blocks, useGpt = true)

        val gpt = installer.buildGpt(layout, driver.blocks, ByteArray(512))
        val le = java.nio.ByteBuffer.wrap(gpt.primaryEntries).order(java.nio.ByteOrder.LITTLE_ENDIAN)

        assertEquals("EBD0A0A2-B9E5-4433-87C0-68B6B72699C7", readGuidLe(le, 0))
        assertEquals(0L, le.getLong(48))
        assertEquals("EBD0A0A2-B9E5-4433-87C0-68B6B72699C7", readGuidLe(le, 128))
        assertEquals(VentoyConstants.GPT_ATTR_NO_AUTOMOUNT, le.getLong(128 + 48))
    }

    @Test
    fun `install writes MBR and can be read back`() {
        val sizeBytes = 256L * 1024 * 1024
        val driver = MemoryBlockDeviceDriver(sizeBytes, 512)
        val installer = VentoyInstaller(driver)
        val bootImg = ByteArray(512) { it.toByte() }
        val coreImg = ByteArray(2047 * 512) { 0x42 }
        val ventoyImg = ByteArray(VentoyConstants.VENTOY_EFI_PART_SIZE_BYTES) { 0x57 }
        installer.install(bootImg, coreImg, ventoyImg, useGpt = false)
        val readMbr = ByteArray(512)
        val buf = java.nio.ByteBuffer.wrap(readMbr)
        driver.read(0, buf)
        assertEquals(VentoyConstants.MBR_SIGNATURE_55, readMbr[510])
        assertEquals(VentoyConstants.MBR_SIGNATURE_AA, readMbr[511])
        assertEquals(0x80.toByte(), readMbr[446])
        assertEquals(VentoyConstants.MBR_PART2_TYPE_EFI.toByte(), readMbr[466])
    }

    @Test
    fun `install writes EFI partition at reserved layout position`() {
        val sizeBytes = 256L * 1024 * 1024
        val reserveSectors = 128L
        val driver = MemoryBlockDeviceDriver(sizeBytes, 512)
        val installer = VentoyInstaller(driver)
        val bootImg = ByteArray(512) { it.toByte() }
        val coreImg = ByteArray(2047 * 512) { 0x42 }
        val ventoyImg = ByteArray(VentoyConstants.VENTOY_EFI_PART_SIZE_BYTES) { 0x57 }
        val layout = installer.calculateLayout(
            diskSectors = driver.blocks,
            useGpt = false,
            reserveSectors = reserveSectors,
        )

        installer.install(
            bootImg = bootImg,
            coreImg = coreImg,
            ventoyDiskImg = ventoyImg,
            useGpt = false,
            reserveSectors = reserveSectors,
        )

        assertEquals(layout.part2StartSector, readUnsignedLeInt(driver.backingBuffer, 470))
        val efiStartByte = (layout.part2StartSector * VentoyConstants.SECTOR_SIZE).toInt()
        val efiEndByte = ((layout.part2EndSector + 1) * VentoyConstants.SECTOR_SIZE - 1).toInt()
        val firstReservedByte = ((layout.part2EndSector + 1) * VentoyConstants.SECTOR_SIZE).toInt()
        assertEquals(0x57.toByte(), driver.backingBuffer[efiStartByte])
        assertEquals(0x57.toByte(), driver.backingBuffer[efiEndByte])
        assertEquals(0x00.toByte(), driver.backingBuffer[firstReservedByte])
    }

    @Test
    fun `install writes GPT structures when requested`() {
        val sizeBytes = 256L * 1024 * 1024
        val driver = MemoryBlockDeviceDriver(sizeBytes, 512)
        val installer = VentoyInstaller(driver)
        val bootImg = ByteArray(512) { it.toByte() }
        val coreImg = ByteArray(2047 * 512) { 0x42 }
        val ventoyImg = ByteArray(VentoyConstants.VENTOY_EFI_PART_SIZE_BYTES) { 0x57 }

        installer.install(bootImg, coreImg, ventoyImg, useGpt = true)

        val protectiveMbr = driver.backingBuffer.copyOfRange(0, 512)
        val primaryHeader = driver.backingBuffer.copyOfRange(512, 1024)
        val backupHeaderStart = driver.backingBuffer.size - 512
        val backupHeader = driver.backingBuffer.copyOfRange(backupHeaderStart, driver.backingBuffer.size)
        assertEquals(VentoyConstants.GPT_PROTECTIVE_MBR_TYPE.toByte(), protectiveMbr[450])
        assertEquals("EFI PART", String(primaryHeader.copyOfRange(0, 8)))
        assertEquals("EFI PART", String(backupHeader.copyOfRange(0, 8)))
    }

    @Test
    fun `install with GPT patches the GRUB boot pointers to the GPT core offset`() {
        val sizeBytes = 256L * 1024 * 1024
        val driver = MemoryBlockDeviceDriver(sizeBytes, 512)
        val installer = VentoyInstaller(driver)
        val bootImg = ByteArray(512) { it.toByte() }
        val coreImg = ByteArray(2047 * 512) { 0x42 }
        val ventoyImg = ByteArray(VentoyConstants.VENTOY_EFI_PART_SIZE_BYTES) { 0x57 }

        installer.install(bootImg, coreImg, ventoyImg, useGpt = true)

        assertEquals(
            VentoyConstants.CORE_IMG_OFFSET_SECTOR_GPT,
            readLeLong(driver.backingBuffer, VentoyConstants.BOOT_IMG_KERNEL_SECTOR_OFFSET),
        )
        assertEquals(
            VentoyConstants.CORE_IMG_OFFSET_SECTOR_GPT + 1,
            readLeLong(
                driver.backingBuffer,
                (VentoyConstants.CORE_IMG_OFFSET_SECTOR_GPT * 512).toInt() +
                    VentoyConstants.CORE_IMG_BLOCKLIST_OFFSET,
            ),
        )
    }

    @Test
    fun `install reports each stage before its write starts`() {
        val delegate = MemoryBlockDeviceDriver(256L * 1024 * 1024, 512)
        val timeline = mutableListOf<String>()
        val driver = TimelineBlockDeviceDriver(delegate, timeline)
        val installer = VentoyInstaller(driver)
        val bootImg = ByteArray(512)
        val coreImg = ByteArray(2047 * 512)
        val ventoyImg = ByteArray(VentoyConstants.VENTOY_EFI_PART_SIZE_BYTES)
        val layout = installer.calculateLayout(driver.blocks, useGpt = false)

        installer.install(bootImg, coreImg, ventoyImg, useGpt = false) { stage, current, total ->
            timeline += "progress:$stage:$current:$total"
        }

        assertProgressBeforeWrite(timeline, "mbr", 0)
        assertProgressBeforeWrite(timeline, "core", VentoyConstants.CORE_IMG_OFFSET_SECTOR_MBR)
        assertProgressBeforeWrite(timeline, "part1", layout.part1StartSector)
        assertProgressBeforeWrite(timeline, "ventoy", layout.part2StartSector)
    }

    @Test
    fun `install rejects a short Ventoy image before writing anything`() {
        val delegate = MemoryBlockDeviceDriver(256L * 1024 * 1024, 512)
        val timeline = mutableListOf<String>()
        val installer = VentoyInstaller(TimelineBlockDeviceDriver(delegate, timeline))

        assertThrows<IllegalArgumentException> {
            installer.install(
                bootImg = ByteArray(512),
                coreImg = ByteArray(2047 * 512),
                ventoyDiskImg = ByteArray(VentoyConstants.VENTOY_EFI_PART_SIZE_BYTES - 1),
                useGpt = false,
            )
        }

        assertTrue(timeline.none { it.startsWith("write:") })
    }

    @Test
    fun `writeSectors writes data larger than one chunk`() {
        val driver = MemoryBlockDeviceDriver(6L * 1024 * 1024, 512)
        val installer = VentoyInstaller(driver)
        val length = 5_000 * 512
        val dataOffset = 3 * 512
        val source = ByteArray(dataOffset + length) { index -> (index % 251).toByte() }
        val data = source.copyOfRange(dataOffset, dataOffset + length)
        val startBlock = 4L
        val sectors = (length / 512).toLong()
        val before = ByteArray(512) { 0x5A.toByte() }
        val after = ByteArray(512) { 0xA5.toByte() }
        installer.writeSectors(startBlock - 1, before)
        installer.writeSectors(startBlock + sectors, after)

        installer.writeSectors(
            blockOffset = startBlock,
            data = source,
            dataOffset = dataOffset,
            length = length,
        )

        val readBack = ByteArray(length)
        driver.read(startBlock, java.nio.ByteBuffer.wrap(readBack))
        assertArrayEquals(data, readBack)
        val beforeBack = ByteArray(512)
        val afterBack = ByteArray(512)
        driver.read(startBlock - 1, java.nio.ByteBuffer.wrap(beforeBack))
        driver.read(startBlock + sectors, java.nio.ByteBuffer.wrap(afterBack))
        assertArrayEquals(before, beforeBack)
        assertArrayEquals(after, afterBack)
    }

    @Test
    fun `MBR uses the final addressable sector on a drive of exactly 2 TiB`() {
        val diskSectors = 1L shl 32
        val installer = VentoyInstaller(SparseBlockDeviceDriver(diskSectors, VentoyConstants.SECTOR_SIZE))
        val layout = installer.calculateLayout(diskSectors, useGpt = false)
        val mbr = installer.buildMbr(layout, ByteArray(512))
        val table = ByteBuffer.wrap(mbr).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        val efiStart = table.getInt(462 + 8).toLong() and 0xFFFF_FFFFL
        val efiLength = table.getInt(462 + 12).toLong() and 0xFFFF_FFFFL
        assertEquals(0xFFFF_FFFFL, efiStart + efiLength - 1)
    }

    @Test
    fun `install on a drive over 2TB places GPT and EFI partition past the 32-bit boundary`() {
        // Just over 2TB at 512 bytes per sector: the EFI partition cannot be
        // addressed with 32-bit LBAs and the exFAT FAT is tens of MiB.
        val diskSectors = 0x1_0001_8000L
        val driver = SparseBlockDeviceDriver(diskSectors, VentoyConstants.SECTOR_SIZE)
        val installer = VentoyInstaller(driver)
        val bootImg = ByteArray(512) { it.toByte() }
        val coreImg = ByteArray(2047 * 512) { 0x42 }
        val ventoyImg = ByteArray(VentoyConstants.VENTOY_EFI_PART_SIZE_BYTES) { 0x57 }

        installer.install(bootImg, coreImg, ventoyImg, useGpt = true)

        val layout = installer.calculateLayout(diskSectors, useGpt = true)
        assertTrue(layout.part2StartSector > 0xFFFF_FFFFL)
        assertEquals(
            0x57.toByte(),
            driver.readSector(layout.part2StartSector)[0],
        )
        assertEquals(
            "EFI PART",
            String(driver.readSector(diskSectors - 1).copyOfRange(0, 8)),
        )
    }

    @Test
    fun `install with MBR on a drive over 2TB fails before any write`() {
        val driver = SparseBlockDeviceDriver(0x1_0001_8000L, VentoyConstants.SECTOR_SIZE)
        val installer = VentoyInstaller(driver)

        val error = assertThrows<IllegalArgumentException> {
            installer.install(
                bootImg = ByteArray(512),
                coreImg = ByteArray(2047 * 512),
                ventoyDiskImg = ByteArray(VentoyConstants.VENTOY_EFI_PART_SIZE_BYTES),
                useGpt = false,
            )
        }

        assertTrue(error.message!!.contains("use GPT"), error.message)
        assertEquals(0, driver.writtenSectorCount)
    }

    @Test
    fun `a non 512-byte sector drive is rejected at construction`() {
        val driver = SparseBlockDeviceDriver(1_000_000L, 4096)

        val error = assertThrows<IllegalArgumentException> {
            VentoyInstaller(driver)
        }

        assertTrue(error.message!!.contains("512-byte sector"), error.message)
        assertEquals(0, driver.writtenSectorCount)
    }

    private fun readUnsignedLeInt(bytes: ByteArray, offset: Int): Long {
        return (bytes[offset].toLong() and 0xFF) or
            ((bytes[offset + 1].toLong() and 0xFF) shl 8) or
            ((bytes[offset + 2].toLong() and 0xFF) shl 16) or
            ((bytes[offset + 3].toLong() and 0xFF) shl 24)
    }

    private fun readLeLong(bytes: ByteArray, offset: Int): Long {
        var value = 0L
        for (index in 7 downTo 0) {
            value = (value shl 8) or (bytes[offset + index].toLong() and 0xFF)
        }
        return value
    }

    private fun readGuidLe(le: java.nio.ByteBuffer, offset: Int): String {
        val msb = ((le.getInt(offset).toLong() and 0xFFFF_FFFFL) shl 32) or
            ((le.getShort(offset + 4).toLong() and 0xFFFFL) shl 16) or
            (le.getShort(offset + 6).toLong() and 0xFFFFL)
        var lsb = 0L
        for (index in 0 until 8) {
            lsb = (lsb shl 8) or (le.get(offset + 8 + index).toLong() and 0xFF)
        }
        return java.util.UUID(msb, lsb).toString().uppercase()
    }

    private fun assertProgressBeforeWrite(
        timeline: List<String>,
        stage: String,
        writeOffset: Long,
    ) {
        val progressIndex = timeline.indexOfFirst { it.startsWith("progress:$stage:0:") }
        val writeIndex = timeline.indexOf("write:$writeOffset")
        assertTrue(progressIndex >= 0, "Missing start event for $stage: $timeline")
        assertTrue(writeIndex >= 0, "Missing write at sector $writeOffset: $timeline")
        assertTrue(
            progressIndex < writeIndex,
            "Expected $stage start before sector $writeOffset write: $timeline",
        )
    }

    private class TimelineBlockDeviceDriver(
        private val delegate: MemoryBlockDeviceDriver,
        private val timeline: MutableList<String>,
    ) : BlockDeviceDriver {
        override val blockSize: Int
            get() = delegate.blockSize
        override val blocks: Long
            get() = delegate.blocks

        override fun read(deviceOffset: Long, buffer: ByteBuffer) {
            delegate.read(deviceOffset, buffer)
        }

        override fun write(deviceOffset: Long, buffer: ByteBuffer) {
            timeline += "write:$deviceOffset"
            delegate.write(deviceOffset, buffer)
        }
    }

    /** Sparse in-memory disk that keeps only written sectors, for multi-TB layouts. */
    private class SparseBlockDeviceDriver(
        override val blocks: Long,
        override val blockSize: Int,
    ) : BlockDeviceDriver {
        private val sectors = HashMap<Long, ByteArray>()

        val writtenSectorCount: Int
            get() = sectors.size

        override fun read(deviceOffset: Long, buffer: ByteBuffer) {
            var offset = deviceOffset
            while (buffer.hasRemaining()) {
                val sector = sectors[offset] ?: ByteArray(blockSize)
                val count = minOf(blockSize, buffer.remaining())
                buffer.put(sector, 0, count)
                offset++
            }
        }

        override fun write(deviceOffset: Long, buffer: ByteBuffer) {
            var offset = deviceOffset
            while (buffer.hasRemaining()) {
                val sector = sectors.getOrPut(offset) { ByteArray(blockSize) }
                val count = minOf(blockSize, buffer.remaining())
                buffer.get(sector, 0, count)
                offset++
            }
        }

        fun readSector(blockOffset: Long): ByteArray {
            val bytes = ByteArray(blockSize)
            read(blockOffset, ByteBuffer.wrap(bytes))
            return bytes
        }
    }
}
