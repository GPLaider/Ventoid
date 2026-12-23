package com.ventoid.app.installer

import android.util.Log
import com.ventoid.app.util.VentoidFileLogger
import com.ventoid.app.usb.BlockDeviceDriver
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.UUID
import java.util.zip.CRC32

/**
 * Ventoy installation logic ported from official C/shell source.
 * See VENTOY_C_SOURCE_ANALYSIS.md for the original layout and formulas.
 */
class VentoyInstaller(
    private val blockDevice: BlockDeviceDriver,
) {
    data class GptDiskStructures(
        val protectiveMbr: ByteArray,
        val primaryHeader: ByteArray,
        val primaryEntries: ByteArray,
        val backupHeader: ByteArray,
        val backupEntries: ByteArray,
    )

    companion object {
        /**
         * Pure layout math shared by [calculateLayout] and the pre-flight checks.
         * Throws IllegalArgumentException when the layout cannot fit.
         */
        internal fun computeLayout(
            diskSectors: Long,
            useGpt: Boolean,
            reserveSectors: Long,
        ): VentoyLayout {
            require(reserveSectors >= 0L) {
                "Reserved space cannot be negative"
            }
            val part1Start = VentoyConstants.PART1_START_SECTOR
            val efiSectors = VentoyConstants.VENTOY_SECTOR_NUM.toLong()
            val gptOverhead = if (useGpt) 34L else 0L
            require(diskSectors > part1Start + efiSectors + gptOverhead) {
                "Disk too small for Ventoy layout"
            }

            val usableEndExclusive = diskSectors - reserveSectors - gptOverhead
            require(usableEndExclusive > part1Start + efiSectors) {
                "Reserved space leaves insufficient room for Ventoy"
            }

            var part1End = usableEndExclusive - efiSectors - 1
            var part2Start = part1End + 1
            val mod = (part2Start % VentoyConstants.ALIGNMENT_SECTORS).toInt()
            if (mod != 0) {
                part1End -= mod
                part2Start = part1End + 1
            }
            require(part1End >= part1Start) {
                "Reserved space leaves insufficient room for the Ventoy data partition"
            }

            val part2End = part2Start + efiSectors - 1
            val part1Count = part1End - part1Start + 1
            ExFatFormatter.computeVolumeLayout(part1Count, ExFatFormatter.sectorsPerCluster(part1Count))
            return VentoyLayout(
                part1StartSector = part1Start,
                part1EndSector = part1End,
                part2StartSector = part2Start,
                part2EndSector = part2End,
                part1SectorCount = part1Count,
                part2SectorCount = efiSectors,
            )
        }

        /** Largest end-of-disk reserve (sectors) that still leaves a formattable layout. */
        fun maxReservableSectors(diskSectors: Long, useGpt: Boolean): Long {
            var low = 0L
            var high = diskSectors.coerceAtLeast(0L)
            while (low < high) {
                val mid = (low + high + 1) / 2
                if (runCatching { computeLayout(diskSectors, useGpt, mid) }.isSuccess) {
                    low = mid
                } else {
                    high = mid - 1
                }
            }
            return low
        }

        /**
         * Pre-flight check run before any byte is written. Throws IOException with a
         * numeric, user-readable message instead of a bare layout require failure.
         */
        @Throws(IOException::class)
        fun validateLayoutFits(diskSectors: Long, useGpt: Boolean, reserveSectors: Long) {
            if (reserveSectors < 0L) {
                throw IOException("Reserved space cannot be negative")
            }
            if (runCatching { computeLayout(diskSectors, useGpt, reserveSectors) }.isSuccess) {
                return
            }
            if (reserveSectors > 0L) {
                val maxReserve = maxReservableSectors(diskSectors, useGpt)
                if (maxReserve > 0L) {
                    throw IOException(
                        String.format(
                            Locale.US,
                            "Reserved space does not fit: %.1f GiB requested, " +
                                "but at most %.1f GiB can be reserved on this drive.",
                            sectorsToGiB(reserveSectors),
                            sectorsToGiB(maxReserve),
                        ),
                    )
                }
                throw IOException(
                    "Reserved space does not fit: this drive only has room for " +
                        "the Ventoy partitions themselves.",
                )
            }
            throw IOException(
                String.format(
                    Locale.US,
                    "Disk too small for Ventoy: %.1f GiB leaves no room for the " +
                        "Ventoy partitions plus a minimal data partition.",
                    sectorsToGiB(diskSectors),
                ),
            )
        }

        private fun sectorsToGiB(sectors: Long): Double {
            return sectors * VentoyConstants.SECTOR_SIZE.toDouble() / (1024.0 * 1024.0 * 1024.0)
        }
    }

    private val blockSize: Int get() = blockDevice.blockSize
    private val totalBlocks: Long get() = blockDevice.blocks

    init {
        require(blockSize == VentoyConstants.SECTOR_SIZE) {
            "Ventoy requires 512-byte sector size, got $blockSize"
        }
    }

    /**
     * Compute partition layout from total disk sector count.
     * Part2 (VTOY_EFI) is fixed at 32MB immediately before any optional reserved end space;
     * part2_start is 4KB-aligned.
     *
     * @param diskSectors Total number of 512-byte sectors on the disk
     * @param useGpt If true, reserve 34 sectors at the end for GPT backup (part1_end = disk - 65536 - 34)
     * @param reserveSectors Extra sectors to leave at the end (e.g. user reserve space)
     */
    fun calculateLayout(
        diskSectors: Long,
        useGpt: Boolean = false,
        reserveSectors: Long = 0L,
    ): VentoyLayout = computeLayout(diskSectors, useGpt, reserveSectors)

    /**
     * Build 512-byte MBR with boot code (first 446 bytes) and two partition entries.
     * Part1: start 2048, type 0x07, active 0x80. Part2: start part2Start, size 65536, type 0xEF, active 0x00.
     */
    fun buildMbr(layout: VentoyLayout, bootCode: ByteArray): ByteArray {
        require(bootCode.size >= VentoyConstants.MBR_BOOT_CODE_SIZE) {
            "Boot code must be at least ${VentoyConstants.MBR_BOOT_CODE_SIZE} bytes"
        }
        val mbr = ByteArray(512)
        bootCode.copyInto(mbr, 0, 0, VentoyConstants.MBR_BOOT_CODE_SIZE)
        writeMbrPartitionEntry(mbr, 446, active = 0x80, type = VentoyConstants.MBR_PART1_TYPE_EXFAT_NTFS.toByte(),
            layout.part1StartSector, layout.part1SectorCount)
        writeMbrPartitionEntry(mbr, 462, active = 0x00, type = VentoyConstants.MBR_PART2_TYPE_EFI.toByte(),
            layout.part2StartSector, layout.part2SectorCount)
        mbr[510] = VentoyConstants.MBR_SIGNATURE_55
        mbr[511] = VentoyConstants.MBR_SIGNATURE_AA
        return mbr
    }

    fun buildProtectiveMbr(diskSectors: Long, bootCode: ByteArray): ByteArray {
        require(bootCode.size >= VentoyConstants.MBR_BOOT_CODE_SIZE) {
            "Boot code must be at least ${VentoyConstants.MBR_BOOT_CODE_SIZE} bytes"
        }
        val mbr = ByteArray(512)
        bootCode.copyInto(mbr, 0, 0, VentoyConstants.MBR_BOOT_CODE_SIZE)
        // GRUB i386-pc boot.img finds core.img through the kernel_sector field at
        // 0x5C. The bundled boot.img targets the MBR layout (core at LBA 1); with
        // GPT the core image starts at LBA 34, behind the GPT header and entries.
        writeLeLong(
            mbr,
            VentoyConstants.BOOT_IMG_KERNEL_SECTOR_OFFSET,
            VentoyConstants.CORE_IMG_OFFSET_SECTOR_GPT,
        )
        val partitionOffset = 446
        mbr[partitionOffset] = 0x00
        mbr[partitionOffset + 1] = 0x00
        mbr[partitionOffset + 2] = 0x02
        mbr[partitionOffset + 3] = 0x00
        mbr[partitionOffset + 4] = VentoyConstants.GPT_PROTECTIVE_MBR_TYPE.toByte()
        mbr[partitionOffset + 5] = 0xFF.toByte()
        mbr[partitionOffset + 6] = 0xFF.toByte()
        mbr[partitionOffset + 7] = 0xFF.toByte()

        val sectorCount = minOf(diskSectors - 1, 0xFFFF_FFFFL)
        writeLeInt(mbr, partitionOffset + 8, 1)
        writeLeInt(mbr, partitionOffset + 12, sectorCount.toInt())
        mbr[510] = VentoyConstants.MBR_SIGNATURE_55
        mbr[511] = VentoyConstants.MBR_SIGNATURE_AA
        return mbr
    }

    fun buildGpt(layout: VentoyLayout, diskSectors: Long, bootCode: ByteArray): GptDiskStructures {
        require(diskSectors > 128) { "Disk too small for GPT" }

        val diskGuid = deterministicGuid("disk:$diskSectors:${layout.part2StartSector}")
        val part1Guid = deterministicGuid("part1:${layout.part1StartSector}:${layout.part1EndSector}")
        val part2Guid = deterministicGuid("part2:${layout.part2StartSector}:${layout.part2EndSector}")
        val entries = ByteArray(128 * 128)

        writeGptPartitionEntry(
            entries = entries,
            entryIndex = 0,
            typeGuid = UUID.fromString("EBD0A0A2-B9E5-4433-87C0-68B6B72699C7"),
            uniqueGuid = part1Guid,
            firstLba = layout.part1StartSector,
            lastLba = layout.part1EndSector,
            name = ExFatFormatter.VOLUME_LABEL,
        )
        writeGptPartitionEntry(
            entries = entries,
            entryIndex = 1,
            typeGuid = UUID.fromString("EBD0A0A2-B9E5-4433-87C0-68B6B72699C7"),
            uniqueGuid = part2Guid,
            firstLba = layout.part2StartSector,
            lastLba = layout.part2EndSector,
            attributes = VentoyConstants.GPT_ATTR_NO_AUTOMOUNT,
            name = "VTOYEFI",
        )

        val entriesCrc32 = crc32(entries)
        val primaryHeader = buildGptHeader(
            currentLba = 1L,
            backupLba = diskSectors - 1,
            firstUsableLba = 34L,
            lastUsableLba = diskSectors - 34,
            diskGuid = diskGuid,
            partitionEntryLba = 2L,
            partitionEntryArrayCrc32 = entriesCrc32,
        )
        val backupHeader = buildGptHeader(
            currentLba = diskSectors - 1,
            backupLba = 1L,
            firstUsableLba = 34L,
            lastUsableLba = diskSectors - 34,
            diskGuid = diskGuid,
            partitionEntryLba = diskSectors - 33,
            partitionEntryArrayCrc32 = entriesCrc32,
        )

        return GptDiskStructures(
            protectiveMbr = buildProtectiveMbr(diskSectors, bootCode),
            primaryHeader = primaryHeader,
            primaryEntries = entries,
            backupHeader = backupHeader,
            backupEntries = entries.copyOf(),
        )
    }

    private fun writeMbrPartitionEntry(
        mbr: ByteArray,
        offset: Int,
        active: Int,
        type: Byte,
        startLba: Long,
        sectorCount: Long,
    ) {
        val maxMbrLba = 0xFFFF_FFFFL
        val endLba = startLba + sectorCount - 1L
        require(
            startLba >= 0L &&
                sectorCount > 0L &&
                startLba <= maxMbrLba &&
                sectorCount <= maxMbrLba &&
                endLba <= maxMbrLba
        ) {
            "MBR supports only 32-bit LBA; use GPT for large disks"
        }
        val start = startLba
        val count = sectorCount
        var nHead = 255
        val nSector = 63
        while (nHead != 0 && (512L * 1024 / nSector / nHead) > 1024) {
            nHead = (nHead * 2).coerceAtMost(255)
        }
        if (nHead == 0) nHead = 255
        val cyl = (start / nSector / nHead).toInt()
        val head = ((start / nSector) % nHead).toInt()
        val sec = (start % nSector).toInt() + 1
        val endCyl = (endLba / nSector / nHead).toInt()
        val endHead = ((endLba / nSector) % nHead).toInt()
        val endSec = (endLba % nSector).toInt() + 1
        mbr[offset] = active.toByte()
        mbr[offset + 1] = head.toByte()
        mbr[offset + 2] = (sec or ((cyl shr 8) shl 6)).toByte()
        mbr[offset + 3] = (cyl and 0xFF).toByte()
        mbr[offset + 4] = type
        mbr[offset + 5] = endHead.toByte()
        mbr[offset + 6] = (endSec or ((endCyl shr 8) shl 6)).toByte()
        mbr[offset + 7] = (endCyl and 0xFF).toByte()
        mbr[offset + 8] = (start and 0xFFL).toByte()
        mbr[offset + 9] = (start shr 8 and 0xFFL).toByte()
        mbr[offset + 10] = (start shr 16 and 0xFFL).toByte()
        mbr[offset + 11] = (start shr 24 and 0xFFL).toByte()
        mbr[offset + 12] = (count and 0xFFL).toByte()
        mbr[offset + 13] = (count shr 8 and 0xFFL).toByte()
        mbr[offset + 14] = (count shr 16 and 0xFFL).toByte()
        mbr[offset + 15] = (count shr 24 and 0xFFL).toByte()
    }

    /**
     * Run full Ventoy install: write MBR (with boot code), core.img, then ventoy.disk.img at part2.
     * Assets are raw bytes (e.g. from assets: boot.img 512 bytes, core.img 2047*512, ventoy.disk.img 32MB).
     */
    @Throws(IOException::class)
    fun install(
        bootImg: ByteArray,
        coreImg: ByteArray,
        ventoyDiskImg: ByteArray,
        useGpt: Boolean = false,
        reserveSectors: Long = 0L,
        progress: ((step: String, current: Long, total: Long) -> Unit)? = null,
    ) {
        val tag = "Ventoid"
        VentoidFileLogger.log("install: layout start")
        try { Log.d(tag, "install: layout start") } catch (_: Exception) { }
        val coreSectors = if (useGpt) {
            VentoyConstants.CORE_IMG_SECTORS_GPT
        } else {
            VentoyConstants.CORE_IMG_SECTORS_MBR
        }
        val coreOffset = if (useGpt) {
            VentoyConstants.CORE_IMG_OFFSET_SECTOR_GPT
        } else {
            VentoyConstants.CORE_IMG_OFFSET_SECTOR_MBR
        }
        val coreBytes = coreSectors * VentoyConstants.SECTOR_SIZE
        require(bootImg.size >= VentoyConstants.MBR_BOOT_CODE_SIZE) {
            "boot.img must be at least ${VentoyConstants.MBR_BOOT_CODE_SIZE} bytes"
        }
        require(coreImg.size >= coreBytes) {
            "core.img must be at least $coreBytes bytes (${coreSectors} sectors)"
        }
        require(ventoyDiskImg.size >= VentoyConstants.VENTOY_EFI_PART_SIZE_BYTES) {
            "ventoy.disk.img must be at least ${VentoyConstants.VENTOY_EFI_PART_SIZE_BYTES} bytes"
        }
        // Pre-flight: fail with a numeric message before a single byte is written.
        validateLayoutFits(totalBlocks, useGpt, reserveSectors)
        val layout = calculateLayout(
            diskSectors = totalBlocks,
            useGpt = useGpt,
            reserveSectors = reserveSectors,
        )
        VentoidFileLogger.log("layout: reserveSectors=$reserveSectors part1Start=${layout.part1StartSector} part1End=${layout.part1EndSector} part2Start=${layout.part2StartSector} part2End=${layout.part2EndSector} part1Count=${layout.part1SectorCount} part2Count=${layout.part2SectorCount}")
        try { Log.d(tag, "layout: part1Start=${layout.part1StartSector} part2Start=${layout.part2StartSector} part1Count=${layout.part1SectorCount}") } catch (_: Exception) { }
        val bootCode = bootImg.copyOf(VentoyConstants.MBR_BOOT_CODE_SIZE)
        progress?.invoke("mbr", 0, 1)
        val tableRegions: List<Pair<Long, ByteArray>>
        if (useGpt) {
            VentoidFileLogger.log("install: writing GPT")
            try { Log.d(tag, "install: writing GPT") } catch (_: Exception) { }
            val gpt = buildGpt(layout, totalBlocks, bootCode)
            tableRegions = listOf(
                0L to gpt.protectiveMbr,
                1L to gpt.primaryHeader,
                2L to gpt.primaryEntries,
                totalBlocks - 33 to gpt.backupEntries,
                totalBlocks - 1 to gpt.backupHeader,
            )
            for ((sector, data) in tableRegions) {
                writeSectors(sector, data)
            }

            val readBack = readSector(0)
            if (readBack[510] != VentoyConstants.MBR_SIGNATURE_55 ||
                readBack[511] != VentoyConstants.MBR_SIGNATURE_AA ||
                readBack[450] != VentoyConstants.GPT_PROTECTIVE_MBR_TYPE.toByte()
            ) {
                VentoidFileLogger.log("GPT protective MBR verification FAILED")
                throw IOException("GPT protective MBR verification failed. Check USB connection.")
            }
            val primaryHeader = readSector(1)
            val signature = "EFI PART".toByteArray(StandardCharsets.US_ASCII)
            if (!primaryHeader.copyOfRange(0, signature.size).contentEquals(signature)) {
                VentoidFileLogger.log("GPT header verification FAILED")
                throw IOException("GPT header verification failed. Check USB connection.")
            }
        } else {
            VentoidFileLogger.log("install: writing MBR")
            try { Log.d(tag, "install: writing MBR") } catch (_: Exception) { }
            val mbr = buildMbr(layout, bootCode)
            tableRegions = listOf(0L to mbr)
            writeSectors(0, mbr)
            val readBack = readSector(0)
            if (readBack[510] != VentoyConstants.MBR_SIGNATURE_55 || readBack[511] != VentoyConstants.MBR_SIGNATURE_AA) {
                VentoidFileLogger.log("MBR verification FAILED: sector 0 read-back does not match (55 AA)")
                throw IOException("MBR verification failed: write did not persist on device. Check USB connection.")
            }
            VentoidFileLogger.log("MBR verification OK")
        }
        progress?.invoke("mbr", 1, 1)
        progress?.invoke("core", 0, coreSectors.toLong())
        VentoidFileLogger.log("install: writing core.img sectors=$coreSectors offset=$coreOffset")
        try { Log.d(tag, "install: writing core.img sectors=$coreSectors offset=$coreOffset") } catch (_: Exception) { }
        val patchedCoreImg = if (useGpt) {
            patchGrubCoreBlockList(coreImg, coreOffset)
        } else {
            coreImg
        }
        writeSectors(coreOffset, patchedCoreImg, 0, coreBytes)
        SampledVerifier.verifyRegion(blockDevice, coreOffset, patchedCoreImg, 0, coreSectors.toLong(), 16)
        progress?.invoke("core", coreSectors.toLong(), coreSectors.toLong())
        progress?.invoke("part1", 0, 1)
        VentoidFileLogger.log("install: formatting part1 exFAT label=${ExFatFormatter.VOLUME_LABEL}")
        try { Log.d(tag, "install: formatting part1 exFAT") } catch (_: Exception) { }
        formatPart1ExFat(layout)
        progress?.invoke("part1", 1, 1)
        val ventoyTotalSectors = VentoyConstants.VENTOY_SECTOR_NUM.toLong()
        progress?.invoke("ventoy", 0, ventoyTotalSectors)
        VentoidFileLogger.log("install: writing ventoy.disk.img at sector ${layout.part2StartSector}")
        try { Log.d(tag, "install: writing ventoy.disk.img at sector ${layout.part2StartSector}") } catch (_: Exception) { }
        val ventoyChunkSectors = SectorWriter.CHUNK_SECTORS
        var ventoyWritten = 0L
        while (ventoyWritten < ventoyTotalSectors) {
            val chunk = minOf(ventoyChunkSectors, ventoyTotalSectors - ventoyWritten).toInt()
            val chunkBytes = chunk * VentoyConstants.SECTOR_SIZE
            writeSectors(
                layout.part2StartSector + ventoyWritten,
                ventoyDiskImg,
                (ventoyWritten * VentoyConstants.SECTOR_SIZE).toInt(),
                chunkBytes
            )
            ventoyWritten += chunk
            progress?.invoke("ventoy", ventoyWritten, ventoyTotalSectors)
        }
        SampledVerifier.verifyRegion(
            blockDevice,
            layout.part2StartSector,
            ventoyDiskImg,
            0,
            ventoyTotalSectors,
        )
        VentoidFileLogger.log("install: final readback start")
        progress?.invoke("verify", 0, 1)
        val readback = FinalReadback(blockDevice)
        for ((sector, data) in tableRegions) {
            readback.verify(sector, data)
        }
        readback.verify(coreOffset, patchedCoreImg, coreBytes)
        visitExFatRegions(layout) { sector, data ->
            readback.verify(sector, data)
        }
        readback.verify(
            layout.part2StartSector,
            ventoyDiskImg,
            VentoyConstants.VENTOY_EFI_PART_SIZE_BYTES,
        ) { completed ->
            if (completed < VentoyConstants.VENTOY_EFI_PART_SIZE_BYTES) {
                progress?.invoke(
                    "verify",
                    completed.toLong(),
                    VentoyConstants.VENTOY_EFI_PART_SIZE_BYTES.toLong(),
                )
            }
        }
        VentoidFileLogger.log("install: done")
        try { Log.d(tag, "install: done") } catch (_: Exception) { }
    }

    /**
     * Format Part1 as Windows-compliant exFAT with volume label "Ventoy".
     * Writes Main/Backup Boot Region (24 sectors), one FAT at sector 24, and root directory.
     */
    @Throws(IOException::class)
    private fun formatPart1ExFat(
        layout: VentoyLayout,
    ) {
        val part1Start = layout.part1StartSector
        visitExFatRegions(layout) { sector, data ->
            writeSectors(sector, data)
            if (sector == part1Start) {
                // Verify first sector of exFAT was written (guards against chunk/device truncation)
                val part1FirstSector = readSector(part1Start)
                val exfatSig = "EXFAT   ".toByteArray(Charsets.US_ASCII)
                if (part1FirstSector.size < 512 ||
                    !part1FirstSector.copyOfRange(3, 11).contentEquals(exfatSig) ||
                    part1FirstSector[510] != 0x55.toByte() || part1FirstSector[511] != 0xAA.toByte()
                ) {
                    VentoidFileLogger.log("exFAT boot sector verification FAILED at sector $part1Start")
                    throw IOException("exFAT boot sector write verification failed. Check USB connection.")
                }
                VentoidFileLogger.log("exFAT boot sector verification OK")
            }
        }
    }

    /**
     * Deterministically enumerate every exFAT region in write order: main and backup
     * boot regions, streamed 1 MiB FAT chunks, bitmap, upcase table, and root directory.
     */
    private fun visitExFatRegions(
        layout: VentoyLayout,
        consume: (Long, ByteArray) -> Unit,
    ) {
        val part1Start = layout.part1StartSector
        val part1Sectors = layout.part1SectorCount
        val spc = ExFatFormatter.sectorsPerCluster(part1Sectors)
        val volumeLayout = ExFatFormatter.computeVolumeLayout(part1Sectors, spc)
        val mainBoot = ExFatFormatter.buildMainBootRegion(
            partitionStartSector = part1Start,
            volumeLengthSectors = part1Sectors,
            sectorsPerCluster = spc,
            fatLengthSectors = volumeLayout.fatLengthSectors,
            clusterHeapOffsetSectors = volumeLayout.clusterHeapOffsetSectors,
        )
        consume(part1Start, mainBoot)
        val backupBoot = ExFatFormatter.buildBackupBootRegion(mainBoot)
        consume(part1Start + 12, backupBoot)
        // Stream the FAT in 1 MiB chunks: multi-TB data partitions need hundreds of
        // MiB of FAT, which must not be allocated as a single buffer on a phone.
        val fatChunkSectors = 2048
        var fatSector = 0
        while (fatSector < volumeLayout.fatLengthSectors) {
            val count = minOf(fatChunkSectors, volumeLayout.fatLengthSectors - fatSector)
            val fatChunk = ExFatFormatter.buildFatRange(volumeLayout, fatSector, count)
            consume(part1Start + 24 + fatSector, fatChunk)
            fatSector += count
        }
        val bitmapOffset = volumeLayout.clusterHeapOffsetSectors +
            (volumeLayout.bitmapFirstCluster - 2L) * spc
        val upcaseOffset = volumeLayout.clusterHeapOffsetSectors +
            (volumeLayout.upcaseFirstCluster - 2L) * spc
        val rootOffset = volumeLayout.clusterHeapOffsetSectors +
            (volumeLayout.rootDirFirstCluster - 2L) * spc

        val bitmap = ExFatFormatter.buildAllocationBitmap(spc, volumeLayout)
        consume(part1Start + bitmapOffset, bitmap)

        val upcase = ExFatFormatter.buildUpcaseTable(spc, volumeLayout.upcaseClusterCount)
        consume(part1Start + upcaseOffset, upcase)

        val root = ExFatFormatter.buildRootDirectoryCluster(spc, volumeLayout)
        consume(part1Start + rootOffset, root)
    }

    /** Read one sector (512 bytes) at the given block offset. Used for write verification. */
    @Throws(IOException::class)
    private fun readSector(blockOffset: Long): ByteArray {
        val buf = ByteBuffer.allocate(blockSize).order(ByteOrder.LITTLE_ENDIAN)
        buf.clear()
        blockDevice.read(blockOffset, buf)
        buf.flip()
        val arr = ByteArray(buf.remaining())
        buf.get(arr)
        return arr
    }

    /** Write all of [data] starting at the given block offset. */
    @Throws(IOException::class)
    fun writeSectors(blockOffset: Long, data: ByteArray) {
        writeSectors(blockOffset, data, 0, data.size)
    }

    /**
     * Write [length] bytes from [data] starting at [dataOffset] to the device at [blockOffset] (in blocks).
     * Length must be a multiple of block size. Delegates to the shared chunked writer, which
     * validates the whole slice and writes at most 2 MiB per device call without copying.
     */
    @Throws(IOException::class)
    fun writeSectors(blockOffset: Long, data: ByteArray, dataOffset: Int, length: Int) {
        blockDevice.writeSectorsChunked(blockOffset, data, dataOffset, length)
    }

    private fun buildGptHeader(
        currentLba: Long,
        backupLba: Long,
        firstUsableLba: Long,
        lastUsableLba: Long,
        diskGuid: UUID,
        partitionEntryLba: Long,
        partitionEntryArrayCrc32: Long,
    ): ByteArray {
        val header = ByteArray(VentoyConstants.SECTOR_SIZE)
        val le = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
        "EFI PART".toByteArray(StandardCharsets.US_ASCII).copyInto(header, 0)
        le.putInt(8, 0x00010000)
        le.putInt(12, 92)
        le.putInt(16, 0)
        le.putInt(20, 0)
        le.putLong(24, currentLba)
        le.putLong(32, backupLba)
        le.putLong(40, firstUsableLba)
        le.putLong(48, lastUsableLba)
        putGuidLe(le, 56, diskGuid)
        le.putLong(72, partitionEntryLba)
        le.putInt(80, 128)
        le.putInt(84, 128)
        le.putInt(88, partitionEntryArrayCrc32.toInt())
        le.putInt(16, crc32(header, 0, 92).toInt())
        return header
    }

    private fun writeGptPartitionEntry(
        entries: ByteArray,
        entryIndex: Int,
        typeGuid: UUID,
        uniqueGuid: UUID,
        firstLba: Long,
        lastLba: Long,
        attributes: Long = 0L,
        name: String,
    ) {
        val offset = entryIndex * 128
        val le = ByteBuffer.wrap(entries).order(ByteOrder.LITTLE_ENDIAN)
        putGuidLe(le, offset, typeGuid)
        putGuidLe(le, offset + 16, uniqueGuid)
        le.putLong(offset + 32, firstLba)
        le.putLong(offset + 40, lastLba)
        le.putLong(offset + 48, attributes)
        val nameBytes = name.toByteArray(StandardCharsets.UTF_16LE)
        nameBytes.copyInto(entries, offset + 56, 0, minOf(nameBytes.size, 72))
    }

    private fun putGuidLe(buffer: ByteBuffer, offset: Int, guid: UUID) {
        buffer.putInt(offset, (guid.mostSignificantBits ushr 32).toInt())
        buffer.putShort(offset + 4, (guid.mostSignificantBits ushr 16).toShort())
        buffer.putShort(offset + 6, guid.mostSignificantBits.toShort())
        val lsb = guid.leastSignificantBits
        for (index in 0 until 8) {
            buffer.put(offset + 8 + index, (lsb ushr (56 - index * 8)).toByte())
        }
    }

    private fun crc32(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size): Long {
        val crc = CRC32()
        crc.update(bytes, offset, length)
        return crc.value
    }

    private fun writeLeInt(target: ByteArray, offset: Int, value: Int) {
        target[offset] = (value and 0xFF).toByte()
        target[offset + 1] = ((value ushr 8) and 0xFF).toByte()
        target[offset + 2] = ((value ushr 16) and 0xFF).toByte()
        target[offset + 3] = ((value ushr 24) and 0xFF).toByte()
    }

    private fun writeLeLong(target: ByteArray, offset: Int, value: Long) {
        for (index in 0 until 8) {
            target[offset + index] = ((value ushr (index * 8)) and 0xFF).toByte()
        }
    }

    /**
     * GRUB i386-pc diskboot.img locates the rest of core.img through the absolute
     * LBA in the block-list entry at 0x1F4. The bundled core.img targets the MBR
     * layout (diskboot at LBA 1, data at LBA 2); with GPT diskboot sits at LBA 34,
     * so its data begins at LBA 35.
     */
    internal fun patchGrubCoreBlockList(coreImg: ByteArray, coreOffset: Long): ByteArray {
        val patched = coreImg.copyOf()
        writeLeLong(patched, VentoyConstants.CORE_IMG_BLOCKLIST_OFFSET, coreOffset + 1)
        return patched
    }

    private fun deterministicGuid(seed: String): UUID {
        return UUID.nameUUIDFromBytes(seed.toByteArray(StandardCharsets.UTF_8))
    }
}
