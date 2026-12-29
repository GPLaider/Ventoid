package com.ventoid.app.installer

import com.ventoid.app.inspect.DriveInspector
import com.ventoid.app.inspect.DriveNote
import com.ventoid.app.inspect.DriveReport
import com.ventoid.app.inspect.PartitionStyle
import com.ventoid.app.inspect.VentoyLayoutInfo

/** Facts shown to the user and checked again after the update-only build reopens the disk. */
data class UpdateTarget(
    val capacity: Long,
    val style: PartitionStyle,
    val layout: VentoyLayoutInfo,
    val installed: String,
    val available: String,
) {
    companion object {
        private val versionPattern = Regex("""[0-9]{1,9}(\.[0-9]{1,9}){1,3}""")

        fun from(report: DriveReport): UpdateTarget? {
            if (!report.ventoyDetected || report.partitionStyle == PartitionStyle.NONE) return null
            if (DriveNote.NEWER_THAN_BUNDLED in report.notes || DriveNote.VERSION_UNREADABLE in report.notes) return null
            val installed = report.ventoyVersion?.takeIf(versionPattern::matches) ?: return null
            val available = report.bundledVersion?.takeIf(versionPattern::matches) ?: return null
            if (DriveInspector.compareVersions(installed, available) > 0) return null
            val layout = report.ventoyLayout ?: return null
            if (layout.dataStartSector == null || layout.dataSectorCount == null || !safeWriteRegions(report)) return null
            return UpdateTarget(report.capacityBytes, report.partitionStyle, layout, installed, available)
        }

        /** Never write a fixed-size EFI image over the data partition or backup GPT. */
        internal fun safeWriteRegions(report: DriveReport): Boolean {
            val layout = report.ventoyLayout ?: return false
            if (layout.hasWriteConflict || report.partitionStyle == PartitionStyle.NONE) return false
            if (report.blockSize != VentoyConstants.SECTOR_SIZE || report.capacityBytes <= 0L) return false
            val sectors = report.capacityBytes / report.blockSize
            val tail = if (report.partitionStyle == PartitionStyle.GPT) 33L else 0L
            if (layout.efiSectorCount != VentoyConstants.VENTOY_SECTOR_NUM.toLong() ||
                layout.efiStartSector < VentoyConstants.PART1_START_SECTOR ||
                layout.efiStartSector > sectors - tail - layout.efiSectorCount
            ) return false
            // A generic 32 MiB ESP alone is insufficient to identify a Ventoy drive.
            val start = layout.dataStartSector
                ?: return layout.dataSectorCount == null && report.ventoyVersion != null
            val count = layout.dataSectorCount ?: return false
            return start >= VentoyConstants.PART1_START_SECTOR && count > 0L &&
                start <= layout.efiStartSector - count
        }
    }
}
