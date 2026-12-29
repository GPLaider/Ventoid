package com.ventoid.app.installer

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
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Sparse full-size MBR integration coverage: installs the previous release into
 * a sparse fake USB pipe, seeds markers, then upgrades to the bundled release
 * across fresh pipes that reject class resets.
 */
class SparseBootUpdateTest {
    @Test
    fun `sparse full size MBR previous install upgrades with fresh pipes`() {
        val sectorSize = VentoyConstants.SECTOR_SIZE
        assertEquals(512, sectorSize, "production Ventoy sector size must be 512")
        val assetsPath = System.getProperty(PREVIOUS_ASSETS_PROPERTY)
        assumeTrue(assetsPath != null, "Set -PventoidPreviousAssets to the previous release assets directory")
        if (assetsPath == null) return
        require(assetsPath.isNotBlank()) { "$PREVIOUS_ASSETS_PROPERTY must not be blank" }
        val previousDir = File(assetsPath)
        require(previousDir.isDirectory) { "Previous release assets directory does not exist" }
        val oldBootFile = File(previousDir, "boot.img")
        val oldCoreFile = File(previousDir, "core.img")
        val oldDiskFile = File(previousDir, "ventoy.disk.img")
        require(oldBootFile.isFile && oldCoreFile.isFile && oldDiskFile.isFile) { "Previous release assets are incomplete" }
        val oldBootImg = oldBootFile.readBytes()
        val oldCoreImg = oldCoreFile.readBytes()
        val oldDiskImg = oldDiskFile.readBytes()
        val bundledBootImg = readAsset("boot/boot.img")
        val bundledCoreImg = readAsset("boot/core.img")
        val bundledDiskImg = readAsset("ventoy/ventoy.disk.img")
        val previousVersion = checkNotNull(DriveInspector.readBundledVentoyVersion(oldDiskImg)) { "previous Ventoy version unreadable" }
        val targetVersion = checkNotNull(DriveInspector.readBundledVentoyVersion(bundledDiskImg)) { "bundled Ventoy version unreadable" }
        assertTrue(DriveInspector.compareVersions(previousVersion, targetVersion) < 0, "previous assets ($previousVersion) must be older than bundled assets ($targetVersion)")

        val diskSectors = resolveDiskSectors()
        val layout = VentoyInstaller.computeLayout(diskSectors = diskSectors, useGpt = false, reserveSectors = 0L)
        val dataStart = layout.part1StartSector
        val dataEnd = layout.part2StartSector
        val tailStart = VentoyUpdater.RESERVED_TAIL_SECTOR
        val tailCount = VentoyUpdater.RESERVED_TAIL_SECTORS
        val dataRange = dataStart until dataEnd
        val tailRange = tailStart until tailStart + tailCount
        assertTrue(dataEnd > dataStart + MARKER_SECTORS * 2, "data partition must fit both markers")
        assertTrue(tailStart + tailCount <= dataStart, "reserved tail must precede the data partition")
        val middleMarker = dataStart + (dataEnd - dataStart) / 2L
        val nearEndMarker = dataEnd - MARKER_SECTORS - 16L
        assertTrue(middleMarker >= dataStart && middleMarker + MARKER_SECTORS <= dataEnd, "middle marker must lie inside the data partition")
        assertTrue(nearEndMarker >= dataStart && nearEndMarker + MARKER_SECTORS <= dataEnd, "near-end marker must lie inside the data partition")
        assertTrue(middleMarker != nearEndMarker, "markers must be distinct")
        val tailMarker = markerBytes(tailCount, sectorSize, seed = 3)
        val markers = listOf(
            Marker(middleMarker, markerBytes(MARKER_SECTORS, sectorSize, seed = 1)),
            Marker(nearEndMarker, markerBytes(MARKER_SECTORS, sectorSize, seed = 2)),
            Marker(tailStart, tailMarker),
        )
        val dataMarkerSectors = listOf(middleMarker, nearEndMarker).flatMap { start ->
            (0 until MARKER_SECTORS).map { start + it }
        }

        val install = sparseSession(null, diskSectors, "initial install") { disk, pipe ->
            VentoyInstaller(LibusboidBlockDevice(disk)).install(
                bootImg = oldBootImg,
                coreImg = oldCoreImg,
                ventoyDiskImg = oldDiskImg,
                useGpt = false,
            )
            seedMarkers(pipe, markers, sectorSize)
        }
        assertWriteOrdering(install.pipe, "initial install")
        assertSeededMarkers(install.pipe, markers, sectorSize, "after initial install")

        val before = sparseSession(install.pipe, diskSectors, "pre-update inspection") { disk, _ ->
            DriveInspector(LibusboidBlockDevice(disk)).inspect(bundledDiskImg)
        }
        val beforeReport = before.result
        assertNoWrites(before.pipe, "pre-update inspection")
        assertReads(before.pipe, "pre-update inspection")
        assertEquals(PartitionStyle.MBR, beforeReport.partitionStyle)
        assertTrue(beforeReport.ventoyDetected, "fixture must be detected as Ventoy")
        assertEquals(previousVersion, beforeReport.ventoyVersion)
        assertEquals(targetVersion, beforeReport.bundledVersion)
        assertTrue(beforeReport.updateAvailable, "older fixture must report an update")
        val beforeLayout = beforeReport.ventoyLayout ?: error("Ventoy layout unavailable")
        assertEquals(dataStart, beforeLayout.dataStartSector ?: error("data start unavailable"))
        assertEquals(dataEnd - dataStart, beforeLayout.dataSectorCount ?: error("data sector count unavailable"))
        assertEquals(dataEnd, beforeLayout.efiStartSector)
        assertSeededMarkers(before.pipe, markers, sectorSize, "after pre-update inspection")
        val beforeSector0 = readSectors(before.pipe, 0L, 1, sectorSize)
        val beforeUuid = diskUuid(beforeSector0)
        val beforeTail = readSectors(before.pipe, tailStart, tailCount, sectorSize)
        assertArrayEquals(tailMarker, beforeTail, "nontrivial reserved tail marker must be seeded")
        val beforeData = snapshotRegion(before.pipe, dataRange)
        assertTrue(beforeData.keys.containsAll(dataMarkerSectors), "seeded markers must populate sparse data sectors")

        val update = sparseSession(before.pipe, diskSectors, "update") { disk, _ ->
            VentoyUpdater(LibusboidBlockDevice(disk)).update(
                bootImg = bundledBootImg,
                coreImg = bundledCoreImg,
                ventoyDiskImg = bundledDiskImg,
            )
        }
        val updateResult = update.result
        val updatePipe = update.pipe
        assertEquals(PartitionStyle.MBR, updateResult.partitionStyle)
        assertEquals(previousVersion, updateResult.previousVersion)
        assertEquals(targetVersion, updateResult.installedVersion)
        assertFalse(updateResult.wasAlreadyCurrent, "previous install must actually update")
        assertWriteOrdering(updatePipe, "update")
        val decodedWrites = assertProtectedWrites(updatePipe, diskSectors, sectorSize, listOf(dataRange, tailRange))
        assertPreserved(updatePipe, dataRange, beforeSector0, beforeTail, beforeData, markers, tailStart, tailCount, sectorSize, "after update")

        val final = sparseSession(updatePipe, diskSectors, "final inspection") { disk, _ ->
            DriveInspector(LibusboidBlockDevice(disk)).inspect(bundledDiskImg)
        }
        val finalReport = final.result
        val finalPipe = final.pipe
        assertNoWrites(finalPipe, "final inspection")
        assertReads(finalPipe, "final inspection")
        assertEquals(PartitionStyle.MBR, finalReport.partitionStyle)
        assertTrue(finalReport.ventoyDetected, "updated fixture must still be Ventoy")
        assertEquals(targetVersion, finalReport.ventoyVersion)
        assertEquals(targetVersion, finalReport.bundledVersion)
        assertFalse(finalReport.updateAvailable, "updated fixture must be current")
        assertPreserved(finalPipe, dataRange, beforeSector0, beforeTail, beforeData, markers, tailStart, tailCount, sectorSize, "after final reopen")
        println("SparseBootUpdateTest OK: sectors=$diskSectors sectorSize=$sectorSize versions=$previousVersion->$targetVersion decodedWrites=$decodedWrites populatedDataSectors=${beforeData.size}")
    }
    /** Opens a fresh pipe, shallow-copying only the sparse block map from the previous session. */
    private fun <T> sparseSession(previous: FakeUsbStoragePipe?, diskSectors: Long, label: String, operation: (ScsiBlockDevice, FakeUsbStoragePipe) -> T): Session<T> {
        val pipe = FakeUsbStoragePipe(lastBlockAddress = diskSectors - 1L, reportedBlockSize = VentoyConstants.SECTOR_SIZE).apply {
            resetControlResult = -1
            previous?.let { blocks.putAll(it.blocks) }
        }
        val result = ScsiBlockDevice(pipe, UsbMassStorageHelper.ventoidUsbOpenConfig).use { disk ->
            disk.init()
            operation(disk, pipe).also { assertFalse(disk.isFaulted, "$label must not fault the SCSI device") }
        }
        assertTrue(pipe.released, "$label must release the interface")
        assertTrue(pipe.closed, "$label must close the pipe")
        assertTrue(pipe.controlTransfers.none { it.request == BulkOnlyConstants.MASS_STORAGE_RESET }, "$label must not send MASS_STORAGE_RESET")
        return Session(result, pipe)
    }
    private fun assertPreserved(pipe: FakeUsbStoragePipe, dataRange: LongRange, beforeSector0: ByteArray, beforeTail: ByteArray, beforeData: Map<Long, ByteArray>, markers: List<Marker>, tailStart: Long, tailCount: Int, sectorSize: Int, label: String) {
        val sector0 = readSectors(pipe, 0L, 1, sectorSize)
        assertArrayEquals(mbrTable(beforeSector0, sectorSize), mbrTable(sector0, sectorSize), "$label changed MBR partition table")
        assertArrayEquals(diskUuid(beforeSector0), diskUuid(sector0), "$label changed disk UUID")
        assertArrayEquals(beforeTail, readSectors(pipe, tailStart, tailCount, sectorSize), "$label changed reserved tail")
        assertSeededMarkers(pipe, markers, sectorSize, label)
        assertRegionEquals(pipe, dataRange, beforeData, label)
    }
    private fun seedMarkers(pipe: FakeUsbStoragePipe, markers: List<Marker>, sectorSize: Int) {
        for (marker in markers) for (offset in 0 until marker.bytes.size step sectorSize) {
            pipe.setBlock(marker.startSector + offset / sectorSize, marker.bytes.copyOfRange(offset, offset + sectorSize))
        }
    }
    private fun assertSeededMarkers(pipe: FakeUsbStoragePipe, markers: List<Marker>, sectorSize: Int, label: String) =
        markers.forEach { marker ->
            assertArrayEquals(
                marker.bytes,
                readSectors(pipe, marker.startSector, marker.bytes.size / sectorSize, sectorSize),
                "$label changed marker at sector ${marker.startSector}",
            )
        }
    private fun markerBytes(sectorCount: Int, sectorSize: Int, seed: Int): ByteArray =
        ByteArray(sectorCount * sectorSize) { index ->
            ((index % sectorSize * 37 + index / sectorSize * 53 + seed * 71 + 11) % 251 + 1).toByte()
        }
    /** Deep-copies only the populated blocks inside the protected region snapshot. */
    private fun snapshotRegion(pipe: FakeUsbStoragePipe, range: LongRange): Map<Long, ByteArray> =
        pipe.blocks.filterKeys { it in range }.mapValues { (_, bytes) -> bytes.copyOf() }
    private fun assertRegionEquals(pipe: FakeUsbStoragePipe, range: LongRange, expected: Map<Long, ByteArray>, label: String) {
        val actual = pipe.blocks.filterKeys { it in range }
        assertEquals(expected.keys, actual.keys, "$label changed sparse data partition key set")
        expected.forEach { (lba, bytes) -> assertArrayEquals(bytes, actual.getValue(lba), "$label changed sparse data sector $lba") }
    }
    private fun readSectors(pipe: FakeUsbStoragePipe, startSector: Long, sectorCount: Int, sectorSize: Int): ByteArray {
        val result = ByteArray(sectorCount * sectorSize)
        for (index in 0 until sectorCount) pipe.blocks[startSector + index]?.copyInto(result, index * sectorSize)
        return result
    }
    private fun assertWriteOrdering(pipe: FakeUsbStoragePipe, label: String) {
        val firstWrite = pipe.commands.indexOfFirst { isWrite(it.opcode) }
        assertTrue(firstWrite >= 0, "$label must issue SCSI writes")
        assertTrue(pipe.commands.take(firstWrite).any { isSync(it.opcode) }, "$label must synchronize cache before any write")
        assertTrue(pipe.commands.drop(firstWrite + 1).any { isRead(it.opcode) }, "$label must verify writes with readback after writing")
        assertTrue(pipe.flushCount > 0, "$label must synchronize cache")
    }
    private fun assertNoWrites(pipe: FakeUsbStoragePipe, label: String) =
        assertEquals(0, pipe.commands.count { isWrite(it.opcode) }, "$label must not issue SCSI writes")
    private fun assertReads(pipe: FakeUsbStoragePipe, label: String) =
        assertTrue(pipe.commands.any { isRead(it.opcode) }, "$label must read through SCSI")
    private fun assertProtectedWrites(pipe: FakeUsbStoragePipe, diskSectors: Long, sectorSize: Int, protectedRanges: List<LongRange>): Int {
        var decoded = 0
        for (command in pipe.commands) {
            val (lba, sectors) = decodeWriteRange(command.opcode, command.cdb) ?: continue
            decoded++
            require(sectors > 0L) { "WRITE must cover at least one sector" }
            require(lba >= 0L && lba <= diskSectors && sectors <= diskSectors - lba) { "WRITE range out of disk bounds: lba=$lba sectors=$sectors disk=$diskSectors" }
            assertEquals(sectors * sectorSize, command.dataLength.toLong(), "write data length must match decoded sector count")
            val end = lba + sectors
            require(protectedRanges.none { lba < it.last + 1 && end > it.first }) { "WRITE [$lba, $end) overlaps protected range $protectedRanges" }
        }
        assertTrue(decoded > 0, "update must issue decoded SCSI writes")
        return decoded
    }
    /** Decodes the full LBA and sector count from SCSI WRITE_10 or WRITE_16 CDBs. */
    private fun decodeWriteRange(opcode: Int, cdb: ByteArray): Pair<Long, Long>? {
        val buffer = ByteBuffer.wrap(cdb).order(ByteOrder.BIG_ENDIAN)
        return when (opcode) {
            Scsi.WRITE_10 -> {
                require(cdb.size >= 10) { "WRITE_10 CDB too short: ${cdb.size}" }
                (buffer.getInt(2).toLong() and 0xFFFF_FFFFL) to (buffer.getShort(7).toLong() and 0xFFFFL)
            }
            Scsi.WRITE_16 -> {
                require(cdb.size >= 16) { "WRITE_16 CDB too short: ${cdb.size}" }
                buffer.getLong(2) to (buffer.getInt(10).toLong() and 0xFFFF_FFFFL)
            }
            else -> null
        }
    }
    private fun mbrTable(sector0: ByteArray, sectorSize: Int): ByteArray = sector0.copyOfRange(446, sectorSize)
    private fun diskUuid(sector0: ByteArray) =
        sector0.copyOfRange(VentoyUpdater.DISK_UUID_OFFSET, VentoyUpdater.DISK_UUID_OFFSET + VentoyUpdater.DISK_UUID_BYTES)
    private fun isWrite(opcode: Int) = opcode == Scsi.WRITE_10 || opcode == Scsi.WRITE_16
    private fun isRead(opcode: Int) = opcode == Scsi.READ_10 || opcode == Scsi.READ_16
    private fun isSync(opcode: Int) = opcode == Scsi.SYNCHRONIZE_CACHE_10 || opcode == Scsi.SYNCHRONIZE_CACHE_16
    private fun resolveDiskSectors(): Long {
        val raw = System.getenv("VENTOID_TEST_SECTORS")
        val sectors = if (raw.isNullOrBlank()) DEFAULT_DISK_SECTORS else raw.trim().toLongOrNull()
            ?: error("VENTOID_TEST_SECTORS must be a positive integer, got '$raw'")
        require(sectors > 0L && sectors <= 0xFFFF_FFFFL) { "VENTOID_TEST_SECTORS must fit the MBR 32-bit sector range, got $sectors" }
        return sectors
    }
    private fun readAsset(relativePath: String): ByteArray =
        listOf("src/main/assets", "app/src/main/assets", "../app/src/main/assets")
            .map { File(it, relativePath) }.firstOrNull(File::isFile)?.readBytes()
            ?: error("Could not locate bundled asset $relativePath")
    private data class Marker(val startSector: Long, val bytes: ByteArray)
    private data class Session<T>(val result: T, val pipe: FakeUsbStoragePipe)
    private companion object {
        const val PREVIOUS_ASSETS_PROPERTY = "ventoid.qemu.previous.assets"
        const val DEFAULT_DISK_SECTORS = 120_000_000L
        const val MARKER_SECTORS = 4
    }
}
