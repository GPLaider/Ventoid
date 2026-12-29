package com.ventoid.app.inspect

import com.ventoid.app.installer.VentoyConstants
import com.ventoid.app.usb.BlockDeviceDriver
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets

/** How the drive is partitioned, as far as the inspector can tell. */
enum class PartitionStyle {
    NONE,
    MBR,
    GPT,
}

/** Location of the Ventoy data and VTOYEFI partitions on the drive. */
data class VentoyLayoutInfo(
    val dataStartSector: Long?,
    val dataSectorCount: Long?,
    val efiStartSector: Long,
    val efiSectorCount: Long,
    val hasWriteConflict: Boolean = false,
)

/** Actionable findings attached to a [DriveReport]. */
enum class DriveNote {
    DISK_EMPTY,
    NOT_VENTOY,
    VERSION_UNREADABLE,
    GPT_RECOMMENDED_OVER_2TB,
    UPDATE_AVAILABLE,
    UP_TO_DATE,
    NEWER_THAN_BUNDLED,
}

data class BootableImage(val path: String, val sizeBytes: Long) {
    val name: String get() = path.substringAfterLast('/')
}

/** Read-only summary of the Ventoy data partition (exFAT part1). */
data class DataPartitionInfo(
    val totalBytes: Long,
    val freeBytes: Long,
    val fileCount: Int,
    val bootableImages: List<BootableImage>,
    val scanLimited: Boolean,
    val emptyImageCount: Int = 0,
    val emptyImageNames: List<String> = emptyList(),
) {
    val bootableCount: Int get() = bootableImages.size
}

data class DriveReport(
    val capacityBytes: Long,
    val blockSize: Int,
    val partitionStyle: PartitionStyle,
    val ventoyDetected: Boolean,
    val ventoyLayout: VentoyLayoutInfo?,
    val ventoyVersion: String?,
    val bundledVersion: String?,
    val updateAvailable: Boolean,
    val gptRecommended: Boolean,
    val notes: List<DriveNote>,
    val dataPartition: DataPartitionInfo? = null,
)

/**
 * Read-only drive analyser. Detects whether a USB drive already carries a Ventoy
 * layout (an MBR 0xEF VTOYEFI partition, or a GPT partition named VTOYEFI), reads
 * the installed Ventoy version from grub/grub.cfg like upstream vtoycli does, and
 * compares it with the version bundled in the app. It never writes to the device.
 */
class DriveInspector(
    private val blockDevice: BlockDeviceDriver,
) {
    @Throws(IOException::class)
    fun inspect(bundledVentoyImage: ByteArray?): DriveReport {
        val blockSize = blockDevice.blockSize
        val capacityBytes = blockDevice.blocks * blockSize.toLong()
        val gptRecommended = isGptRecommended(capacityBytes)
        val notes = linkedSetOf<DriveNote>()
        if (gptRecommended) notes += DriveNote.GPT_RECOMMENDED_OVER_2TB
        val bundledVersion = bundledVentoyImage?.let(::readBundledVentoyVersion)

        val source = BlockDeviceSectorSource(blockDevice)
        val sector0 = source.readSectors(0, 1)
        if (!hasMbrSignature(sector0)) {
            notes += DriveNote.DISK_EMPTY
            return DriveReport(
                capacityBytes = capacityBytes,
                blockSize = blockSize,
                partitionStyle = PartitionStyle.NONE,
                ventoyDetected = false,
                ventoyLayout = null,
                ventoyVersion = null,
                bundledVersion = bundledVersion,
                updateAvailable = false,
                gptRecommended = gptRecommended,
                notes = notes.toList(),
            )
        }

        val style: PartitionStyle
        val layout: VentoyLayoutInfo?
        if (isProtectiveMbr(sector0)) {
            style = PartitionStyle.GPT
            layout = readGptVentoyLayout(source)
        } else {
            style = PartitionStyle.MBR
            layout = readMbrVentoyLayout(sector0)
        }
        // Type 0xEF and size alone also match ordinary MBR EFI system partitions.
        // GPT has its own partition name. On MBR, require the FAT label before
        // offering a repair, even when the GRUB version cannot be read.
        val efiVolume = layout?.let {
            runCatching { Fat16Volume.open(BlockDeviceSectorSource(blockDevice, it.efiStartSector)) }
                .getOrNull()?.takeIf { volume -> volume.volumeLabel.equals(EFI_NAME, ignoreCase = true) }
        }
        if (layout == null || (style == PartitionStyle.MBR && efiVolume == null)) {
            notes += DriveNote.NOT_VENTOY
            return DriveReport(
                capacityBytes = capacityBytes,
                blockSize = blockSize,
                partitionStyle = style,
                ventoyDetected = false,
                ventoyLayout = null,
                ventoyVersion = null,
                bundledVersion = bundledVersion,
                updateAvailable = false,
                gptRecommended = gptRecommended,
                notes = notes.toList(),
            )
        }

        val grubCfg = runCatching { efiVolume?.readTextFile(GRUB_CFG_PATH) }.getOrNull()
        val ventoyVersion = grubCfg?.let(::extractVentoyVersion)
        if (ventoyVersion == null) notes += DriveNote.VERSION_UNREADABLE

        val versionComparison = if (ventoyVersion != null && bundledVersion != null) {
            compareVersions(ventoyVersion, bundledVersion)
        } else {
            null
        }
        val updateAvailable = versionComparison != null && versionComparison < 0
        if (versionComparison != null) {
            notes += when {
                versionComparison < 0 -> DriveNote.UPDATE_AVAILABLE
                versionComparison > 0 -> DriveNote.NEWER_THAN_BUNDLED
                else -> DriveNote.UP_TO_DATE
            }
        }

        val dataPartition = readDataPartitionInfo(layout)

        return DriveReport(
            capacityBytes = capacityBytes,
            blockSize = blockSize,
            partitionStyle = style,
            ventoyDetected = true,
            ventoyLayout = layout,
            ventoyVersion = ventoyVersion,
            bundledVersion = bundledVersion,
            updateAvailable = updateAvailable,
            gptRecommended = gptRecommended,
            notes = notes.toList(),
            dataPartition = dataPartition,
        )
    }

    /** Lists the ISO files and free space of the exFAT data partition, if present. */
    private fun readDataPartitionInfo(layout: VentoyLayoutInfo): DataPartitionInfo? {
        val dataStart = layout.dataStartSector ?: return null
        return runCatching {
            val volume = ExFatVolume.open(BlockDeviceSectorSource(blockDevice, dataStart))
                ?: return@runCatching null
            val listing = volume.listEntries()
            val files = listing.entries.filter { !it.isDirectory }
            val bootable = files.filter { isBootableImageName(it.name) }
            val emptyImages = bootable.filter { it.validDataBytes == 0L }
            DataPartitionInfo(
                totalBytes = (layout.dataSectorCount ?: 0L) * SectorSource.SECTOR_SIZE,
                freeBytes = runCatching { volume.freeSpaceBytes() }.getOrNull() ?: -1L,
                fileCount = files.size,
                bootableImages = bootable.map { BootableImage(it.path, it.sizeBytes) },
                scanLimited = listing.limited,
                emptyImageCount = emptyImages.size,
                emptyImageNames = emptyImages.take(MAX_REPORT_NAMES).map { it.name },
            )
        }.getOrNull()
    }

    private fun hasMbrSignature(sector0: ByteArray): Boolean {
        return sector0.size >= SectorSource.SECTOR_SIZE &&
            sector0[510] == VentoyConstants.MBR_SIGNATURE_55 &&
            sector0[511] == VentoyConstants.MBR_SIGNATURE_AA
    }

    private fun isProtectiveMbr(sector0: ByteArray): Boolean {
        for (index in 0 until VentoyConstants.MBR_PARTITION_ENTRIES) {
            val offset = 446 + index * VentoyConstants.MBR_PARTITION_ENTRY_SIZE
            if (sector0[offset + 4] == VentoyConstants.GPT_PROTECTIVE_MBR_TYPE.toByte()) {
                return true
            }
        }
        return false
    }

    private fun readMbrVentoyLayout(sector0: ByteArray): VentoyLayoutInfo? {
        var dataStart: Long? = null
        var dataCount: Long? = null
        var efiStart: Long? = null
        var efiCount: Long? = null
        val otherPartitions = mutableListOf<LongRange>()
        var ambiguousEfi = false
        for (index in 0 until VentoyConstants.MBR_PARTITION_ENTRIES) {
            val offset = 446 + index * VentoyConstants.MBR_PARTITION_ENTRY_SIZE
            val type = sector0[offset + 4].toInt() and 0xFF
            val start = leUint(sector0, offset + 8)
            val count = leUint(sector0, offset + 12)
            if (type == 0 || count == 0L) continue
            if (type == VentoyConstants.MBR_PART2_TYPE_EFI && count == VentoyConstants.VENTOY_SECTOR_NUM.toLong()) {
                if (efiStart != null) ambiguousEfi = true
                efiStart = start
                efiCount = count
                continue
            }
            otherPartitions += start until (start + count)
            when (type) {
                VentoyConstants.MBR_PART1_TYPE_EXFAT_NTFS, MBR_TYPE_FAT32_CHS, MBR_TYPE_FAT32_LBA -> {
                    if (dataStart == null) {
                        dataStart = start
                        dataCount = count
                    }
                }
            }
        }
        val start = efiStart ?: return null
        return VentoyLayoutInfo(
            dataStartSector = dataStart,
            dataSectorCount = dataCount,
            efiStartSector = start,
            efiSectorCount = efiCount ?: return null,
            hasWriteConflict = ambiguousEfi || conflictsWithUpdate(start, otherPartitions),
        )
    }

    /** Account for all occupied entries, including filesystems the inspector cannot browse. */
    private fun conflictsWithUpdate(efiStart: Long, others: List<LongRange>): Boolean {
        val efiSize = VentoyConstants.VENTOY_SECTOR_NUM.toLong()
        if (efiStart < VentoyConstants.PART1_START_SECTOR || efiStart > blockDevice.blocks - efiSize) return true
        return others.any { range ->
            range.isEmpty() || range.first < VentoyConstants.PART1_START_SECTOR || range.last >= blockDevice.blocks ||
                (range.first < efiStart + efiSize && range.last >= efiStart)
        }
    }

    @Throws(IOException::class)
    private fun readGptVentoyLayout(source: SectorSource): VentoyLayoutInfo? {
        val header = source.readSectors(1, 1)
        val signature = GPT_SIGNATURE.toByteArray(StandardCharsets.US_ASCII)
        if (!header.copyOfRange(0, signature.size).contentEquals(signature)) return null
        val le = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
        val backupLba = le.getLong(32)
        val firstUsable = le.getLong(40)
        val lastUsable = le.getLong(48)
        val entriesLba = le.getLong(72)
        val entryCount = le.getInt(80)
        val entrySize = le.getInt(84)
        if (entriesLba < 2 || entryCount <= 0 || entrySize < 128 ||
            entryCount.toLong() * entrySize > MAX_GPT_ENTRIES_BYTES
        ) {
            return null
        }
        val totalBytes = entryCount * entrySize
        val sectors = (totalBytes + SectorSource.SECTOR_SIZE - 1) / SectorSource.SECTOR_SIZE
        if (entriesLba > blockDevice.blocks - sectors) return null
        val entries = source.readSectors(entriesLba, sectors)
        // Updating core.img starts at LBA 34. A larger or shifted table stays inspectable.
        var conflict = entriesLba > VentoyConstants.CORE_IMG_OFFSET_SECTOR_GPT - sectors ||
            backupLba != blockDevice.blocks - 1 || firstUsable < entriesLba + sectors ||
            firstUsable > lastUsable || lastUsable >= backupLba - sectors
        val otherPartitions = mutableListOf<LongRange>()

        var dataStart: Long? = null
        var dataCount: Long? = null
        var efiStart: Long? = null
        var efiCount: Long? = null
        for (index in 0 until entryCount) {
            val offset = index * entrySize
            if (offset + 128 > entries.size) break
            var typeZero = true
            for (i in 0 until 16) {
                if (entries[offset + i] != 0.toByte()) {
                    typeZero = false
                    break
                }
            }
            if (typeZero) continue
            val firstLba = leLong(entries, offset + 32)
            val lastLba = leLong(entries, offset + 40)
            if (firstLba < firstUsable || lastLba > lastUsable || firstLba > lastLba) conflict = true
            val name = utf16Name(entries, offset + 56, 72)
            if (name == EFI_NAME) {
                if (efiStart != null) conflict = true
                efiStart = firstLba
                efiCount = lastLba - firstLba + 1
            } else {
                if (!conflict) otherPartitions += firstLba..lastLba
                if (name == DATA_GPT_NAME) {
                    dataStart = firstLba
                    dataCount = lastLba - firstLba + 1
                }
            }
        }
        val start = efiStart ?: return null
        return VentoyLayoutInfo(
            dataStartSector = dataStart,
            dataSectorCount = dataCount,
            efiStartSector = start,
            efiSectorCount = efiCount ?: return null,
            hasWriteConflict = conflict || conflictsWithUpdate(start, otherPartitions),
        )
    }

    private fun utf16Name(bytes: ByteArray, offset: Int, maxBytes: Int): String {
        val name = StringBuilder()
        var index = offset
        val end = minOf(offset + maxBytes, bytes.size - 1)
        while (index + 1 <= end) {
            val codeUnit = (bytes[index].toInt() and 0xFF) or
                ((bytes[index + 1].toInt() and 0xFF) shl 8)
            if (codeUnit == 0) break
            name.append(codeUnit.toChar())
            index += 2
        }
        return name.toString()
    }

    companion object {
        private const val EFI_NAME = "VTOYEFI"
        private const val DATA_GPT_NAME = "Ventoy"
        private const val GPT_SIGNATURE = "EFI PART"
        private const val MBR_TYPE_FAT32_CHS = 0x0B
        private const val MBR_TYPE_FAT32_LBA = 0x0C
        private const val MAX_GPT_ENTRIES_BYTES = 16 * 1024 * 1024
        private const val MAX_REPORT_NAMES = 5
        private val GRUB_CFG_PATH = listOf("GRUB", "GRUB.CFG")
        private val BOOTABLE_EXTENSIONS = setOf("iso", "img", "vhd", "vhdx", "vdi", "wim", "efi")
        private val versionPattern = Regex("""set\s+VENTOY_VERSION\s*=\s*"([^"]+)""")

        /** LBA 0 through 0xFFFFFFFF inclusive give 2^32 addressable sectors. */
        const val MBR_MAX_ADDRESSABLE_BYTES: Long = 0x1_0000_0000L * SectorSource.SECTOR_SIZE

        /** Drives beyond the MBR limit need GPT to keep the whole capacity usable. */
        fun isGptRecommended(capacityBytes: Long): Boolean {
            return capacityBytes > MBR_MAX_ADDRESSABLE_BYTES
        }

        /** Ventoy-bootable image extensions, matched case-insensitively. */
        fun isBootableImageName(name: String): Boolean {
            val dot = name.lastIndexOf('.')
            if (dot < 0 || dot == name.length - 1) return false
            return name.substring(dot + 1).lowercase() in BOOTABLE_EXTENSIONS
        }

        internal fun extractVentoyVersion(grubCfg: String): String? {
            return versionPattern.find(grubCfg)?.groupValues?.get(1)
        }

        /** Compares dotted numeric versions (1.0.99 < 1.1.0); missing parts count as 0. */
        fun compareVersions(first: String, second: String): Int {
            val a = first.split('.').map { it.toIntOrNull() ?: 0 }
            val b = second.split('.').map { it.toIntOrNull() ?: 0 }
            for (index in 0 until maxOf(a.size, b.size)) {
                val x = a.getOrElse(index) { 0 }
                val y = b.getOrElse(index) { 0 }
                if (x != y) return x.compareTo(y)
            }
            return 0
        }

        /** Reads VENTOY_VERSION from grub/grub.cfg inside the bundled ventoy.disk.img. */
        fun readBundledVentoyVersion(ventoyDiskImage: ByteArray): String? {
            return runCatching {
                Fat16Volume.open(ByteArraySectorSource(ventoyDiskImage))
                    ?.readTextFile(GRUB_CFG_PATH)
            }.getOrNull()?.let(::extractVentoyVersion)
        }
    }
}
