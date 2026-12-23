package io.github.gplaider.libusboid

import java.io.IOException
import java.nio.ByteBuffer
import org.junit.Assert.*
import org.junit.Test

class HighLbaCheckTest {
    private val high = 1L shl 32
    private fun media(size: Int = 512, wraps: Boolean = false) =
        FakeUsbStoragePipe(lastBlockAddress = high * 3, reportedBlockSize = size).also { target ->
            if (wraps) target.mapSector = { it % high }
        }
    private fun FakeUsbStoragePipe.open() =
        ScsiBlockDevice(this).apply { init(); enableHighLbaChecks() }

    private fun assertSingleCoverage(disk: FakeUsbStoragePipe, start: Long) {
        var lba = start
        for (cmd in disk.commands.filter { it.opcode == Scsi.WRITE_16 || it.opcode == Scsi.WRITE_10 }) {
            assertEquals(Scsi.WRITE_16, cmd.opcode)
            val cdb = ByteBuffer.wrap(cmd.cdb)
            assertEquals(lba, cdb.getLong(2))
            val count = cdb.getInt(10)
            assertTrue(count in 1..4)
            assertEquals(count * disk.reportedBlockSize, cmd.dataLength)
            lba += count
        }
        assertEquals(start + 4, lba)
    }

    @Test fun noExtraCommandsIfTheWriteEndsExactlyAtTheBoundary() {
        val disk = media()
        disk.open().use { dev ->
            val start = disk.commands.size
            dev.writeVerified(high - 2, ByteArray(1024))
            assertEquals(listOf(Scsi.WRITE_16, Scsi.SYNCHRONIZE_CACHE_16, Scsi.READ_16),
                disk.commands.drop(start).map { it.opcode })
        }
    }

    @Test fun accurateDeviceRetainsItsLowerSectorsOnBothSidesOfAWrap() {
        for (size in listOf(512,4096)) for (start in listOf(high - 2, high, high + 7, 2 * high - 1)) {
            val disk = media(size)
            val data = ByteArray(4 * size + 14) { (it / size + 3).toByte() }
            val lower = ByteArray(size) { 72 }
            val positions = (start until start + 4).filter { it >= high }.map { it % high }
            for (k in positions) disk.setBlock(k, lower)
            disk.open().use { dev ->
                dev.seek(5L * size)
                dev.writeVerifiedBatch(start, data, 7, 4 * size)
                assertFalse(dev.isFaulted)
                for (k in positions) assertArrayEquals(lower, disk.getBlock(k))
                for (i in 0..3) assertArrayEquals(data.copyOfRange(7+i*size, 7+(i+1)*size), disk.getBlock(start+i))
                assertEquals(1, disk.flushCount)
                assertSingleCoverage(disk, start)
            }
        }
    }

    @Test fun highWriteAndReadBothWrapSoOrdinaryReadbackMissesIt() {
        val disk = media(wraps = true)
        ScsiBlockDevice(disk).use { dev ->
            dev.init()
            dev.writeVerified(high + 7, ByteArray(512) { 6 })
            assertFalse(dev.isFaulted)
            assertEquals(setOf(7L), disk.blocks.keys)
        }
    }

    @Test fun detectsAChangedByteAndNeverReplaysOrIssuesAnotherCommand() {
        for (size in listOf(512,4096)) for (start in listOf(high - 2, high, high + 7, 2 * high - 1)) {
            val disk = media(size, wraps = true)
            val data = ByteArray(4 * size + 14)
            data[7 + 4 * size - 1] = 6
            if (start == 2 * high - 1) {
                disk.open().use { dev ->
                    val denied = assertThrows(IndistinguishableAddressException::class.java) {
                        dev.writeVerifiedBatch(start, data, 7, 4 * size)
                    }
                    assertEquals(start, denied.lba)
                    assertFalse(disk.commands.any { it.opcode == Scsi.WRITE_16 })
                    assertTrue(disk.closed)
                }
                continue
            }
            disk.open().use { dev ->
                val error = assertThrows(WriteUncertainException::class.java) {
                    dev.writeVerifiedBatch(start, data, 7, 4 * size)
                }
                val changed = error.cause as UnexpectedSectorChangeException
                assertEquals((start + 3) % high, changed.lba)
                assertEquals((changed.lba + 1) * size - 1, changed.byteOffset)
                assertEquals(start, error.lba)
                assertEquals(4, error.blocks)
                assertTrue(dev.isFaulted)
                assertSingleCoverage(disk, start)
                assertEquals(1, disk.flushCount)
                val count = disk.commands.size
                assertThrows(TransportFaultedException::class.java) { dev.flush() }
                assertThrows(TransportFaultedException::class.java) { dev.readBlocks(0,ByteArray(size)) }
                assertThrows(TransportFaultedException::class.java) { dev.writeVerified(start, data, 7, 4 * size) }
                assertEquals(count, disk.commands.size)
            }
        }
    }

    @Test fun aSecondWrappedRangeIsIndependentlyObserved() {
        for (size in listOf(512,4096)) {
            val disk = media(size)
            disk.mapSector = { if (it >= 2 * high) it % high else it }
            val data = ByteArray(4 * size).apply { this[0] = 5; this[lastIndex] = 6 }
            disk.open().use { dev ->
                val error = assertThrows(WriteUncertainException::class.java) {
                    dev.writeVerifiedBatch(2 * high - 1, data, 0, data.size)
                }
                val changed = error.cause as UnexpectedSectorChangeException
                assertEquals(2L, changed.lba)
                assertEquals(3L * size - 1, changed.byteOffset)
                assertTrue(dev.isFaulted)
                assertSingleCoverage(disk, 2 * high - 1)
            }
        }
    }

    @Test fun aLongIdenticalPrefixCannotHideTheFinalSector() {
        for (size in listOf(512,4096)) {
            val disk = media(size, wraps = true)
            val data = ByteArray(2 * 1048576 + 3 * size)
            data[data.lastIndex] = 10
            disk.open().use { dev ->
                val failure = assertThrows(WriteUncertainException::class.java) { dev.writeVerified(high, data) }
                assertEquals(data.lastIndex.toLong(), (failure.cause as UnexpectedSectorChangeException).byteOffset)
            }
        }
    }

    @Test fun identicalDataCannotProvePlacementEvenOnAnAccurateDevice() {
        for (wrapping in listOf(true, false)) for (b in listOf(512,4096)) {
            val disk = media(b, wrapping)
            disk.open().use { dev ->
                val error = assertThrows(IndistinguishableAddressException::class.java) {
                    dev.writeVerified(high, ByteArray(3 * b))
                }
                assertEquals(high, error.lba)
                assertTrue(disk.closed)
                assertEquals(0, disk.flushCount)
                assertFalse(disk.commands.any { it.opcode == Scsi.WRITE_16 })
                assertThrows(IOException::class.java) { dev.readBlocks(0, ByteArray(b)) }
            }
        }
    }

    @Test fun accurateHighDataCanDifferAtOnlyTheLastByteWhenLowerDataAlreadyMatches() {
        val disk = media()
        val data = ByteArray(2 * 1048576 + 512)
        val last = high + data.size / 512 - 1
        disk.setBlock(last, ByteArray(512).also { it[511] = 7 })
        disk.open().use { dev ->
            dev.writeVerified(high, data)
            assertFalse(dev.isFaulted)
            assertArrayEquals(ByteArray(512), disk.getBlock(last))
        }
    }

    @Test fun aPriorDistinctPairMustStillDifferAndBeInThisAddressRange() {
        for (nextRange in listOf(true, false)) {
            val disk = media()
            disk.open().use { dev ->
                dev.writeVerified(high, ByteArray(512) { 6 })
                dev.writeVerified(high + 1, ByteArray(512))
                assertEquals(2, disk.flushCount)
                if (!nextRange) disk.mapSector = { it % high }
                val second = (if (nextRange) 2 * high else high) + 2
                assertThrows(IndistinguishableAddressException::class.java) {
                    dev.writeVerified(second, ByteArray(512))
                }
                assertEquals(2, disk.flushCount)
                assertTrue(disk.closed)
            }
        }
    }

    @Test fun noWriteAfterUnreadablePreflightAndPermanentStopAfterFailedPostRead() {
        for (failOn in listOf(1,2)) {
            val disk = media()
            disk.open().use { dev ->
                var low = 0
                disk.customCommandHandler = {
                    if (it.opcode == Scsi.READ_16 && ByteBuffer.wrap(it.cdb).getLong(2) == 6L && ++low == failOn)
                        throw IOException("Observation failed")
                    null
                }
                val error = assertThrows(IOException::class.java) { dev.writeVerified(high+6, ByteArray(512) { 9 }) }
                assertEquals(failOn,low)
                assertEquals(failOn-1,disk.commands.count { it.opcode == Scsi.WRITE_16 })
                assertEquals(failOn==2,error is WriteUncertainException)
                if (failOn==2) assertTrue(dev.isFaulted) else assertTrue(disk.closed)
            }
        }
    }

    @Test fun invalidInputDoesNotTriggerLowReads() {
        val disk = media()
        disk.open().use { dev ->
            val before = disk.commands.size
            assertThrows(IOException::class.java) { dev.writeVerified(3*high, ByteArray(1024)) }
            assertThrows(IllegalArgumentException::class.java) { dev.writeVerified(high, ByteArray(513)) }
            assertThrows(IllegalArgumentException::class.java) { dev.writeVerified(high, ByteArray(512),7,512) }
            assertEquals(before, disk.commands.size)
        }
    }

    private fun FakeUsbStoragePipe.covering(bytes: Long) =
        ScsiBlockDevice(this).apply { init(); enableHighLbaChecks(bytes) }

    private fun FakeUsbStoragePipe.highReads() = commands.filter {
        it.opcode == Scsi.READ_16 && ByteBuffer.wrap(it.cdb).getLong(2) >= high
    }

    @Test fun aChangingFirstPageCanExposeAnAliasWithoutWritingAHighAddress() {
        for (size in listOf(512, 4096)) for (at in listOf(0, 65535)) {
            val disk = media(size, wraps = true)
            val src = ByteArray(65536 + 29)
            src[13 + at] = 19
            disk.covering(high * size + 65536).use { dev ->
                val failure = assertThrows(WriteUncertainException::class.java) {
                    dev.writeVerifiedBatch(0, src, 13, 65536)
                }
                val changed = failure.cause as UnexpectedSectorChangeException
                assertEquals(high * size + at, changed.byteOffset)
                assertEquals(high + at / size, changed.lba)
                assertTrue(dev.isFaulted)
                assertEquals(1, disk.flushCount)
                var next = 0L
                for (command in disk.commands.filter { it.opcode == Scsi.WRITE_16 || it.opcode == Scsi.WRITE_10 }) {
                    assertEquals(Scsi.WRITE_16, command.opcode)
                    val block = ByteBuffer.wrap(command.cdb)
                    assertEquals(next, block.getLong(2))
                    val count = block.getInt(10)
                    assertTrue(count in 1..(65536 / size))
                    assertTrue(next + count <= 65536L / size)
                    assertEquals(count * size, command.dataLength)
                    next += count
                }
                assertEquals(65536L / size, next)
                val reads = if (at == 0) listOf(size, size) else listOf(size, 65536 - size, size)
                assertEquals(reads, disk.highReads().map { it.dataLength })
                assertEquals(19.toByte(), disk.getBlock((at / size).toLong())[at % size])
                val n = disk.commands.size
                assertThrows(IOException::class.java) { dev.writeVerified(0, ByteArray(size)) }
                assertThrows(IOException::class.java) { dev.flush() }
                assertEquals(n, disk.commands.size)
            }
        }
    }

    @Test fun theProbeFitsThePlannedImageTheMediaAndTheFirstWrite() {
        for (size in listOf(512, 4096)) for (image in listOf(1, 3, 8)) for (medium in listOf(1, 5, 9)) {
            val disk = FakeUsbStoragePipe(lastBlockAddress = high + medium - 1, reportedBlockSize = size)
            disk.covering((high + image) * size).use { dev ->
                val covered = minOf(medium, image, 4)
                val data = ByteArray(4 * size).also { it[covered * size - 1] = 12 }
                dev.writeVerifiedBatch(0, data, 0, data.size)
                val reads = if (covered == 1) listOf(size, size) else listOf(size, (covered - 1) * size, size)
                assertEquals(reads, disk.highReads().map { it.dataLength })
                assertFalse(dev.isFaulted)
                assertEquals(1, disk.flushCount)
                assertArrayEquals(ByteArray(size), disk.getBlock(high))
                assertSingleCoverage(disk, 0)
            }
        }
    }

    @Test fun shortAndUnknownSourcesDoNotTriggerAProbeAtTheBeginning() {
        for (size in listOf(512, 4096)) for (planned in listOf(-1L, 0L, high * size, (high + 1) * size - 1)) {
            val disk = media(size, wraps = true)
            disk.covering(planned).use { dev ->
                dev.writeVerified(0, ByteArray(size) { 9 })
                assertTrue(disk.highReads().isEmpty())
                assertThrows(WriteUncertainException::class.java) {
                    dev.writeVerified(high, ByteArray(size) { 18 })
                }
            }
        }
    }

    @Test fun anIdenticalPrefixProvidesNoShortcutAtTheHighBoundary() {
        for (alias in listOf(true, false)) {
            val disk = media(wraps = alias)
            disk.covering((high + 1) * 512).use { dev ->
                dev.writeVerified(0, ByteArray(512))
                assertEquals(1, disk.highReads().size)
                assertThrows(IndistinguishableAddressException::class.java) { dev.writeVerified(high, ByteArray(512)) }
                assertTrue(disk.closed)
                assertEquals(1, disk.flushCount)
            }
        }
    }

    @Test fun aDifferenceAtTheStartMustStillBeObservableLater() {
        for (alias in listOf(true, false)) {
            val disk = media()
            disk.covering((high + 3) * 512).use { dev ->
                dev.writeVerified(0, ByteArray(512) { 3 })
                if (alias) {
                    disk.mapSector = { it % high }
                    assertThrows(IndistinguishableAddressException::class.java) { dev.writeVerified(high + 2, ByteArray(512)) }
                    assertTrue(disk.closed)
                    assertEquals(1, disk.flushCount)
                } else {
                    dev.writeVerified(high + 2, ByteArray(512))
                    assertEquals(2, disk.flushCount)
                }
            }
        }
    }

    @Test fun aFailedObservationStopsAtTheCorrectSideOfTheFirstWrite() {
        for (failOn in 1..2) {
            val disk = media()
            disk.covering((high + 1) * 512).use { dev ->
                var seen = 0
                disk.customCommandHandler = {
                    if (it.opcode == Scsi.READ_16 && ByteBuffer.wrap(it.cdb).getLong(2) == high && ++seen == failOn)
                        throw IOException("Observation failed")
                    null
                }
                val error = assertThrows(IOException::class.java) { dev.writeVerified(0, ByteArray(512) { 9 }) }
                assertEquals(failOn, seen)
                assertEquals(failOn - 1, disk.commands.count { it.opcode == Scsi.WRITE_16 })
                assertEquals(failOn - 1, disk.flushCount)
                assertEquals(failOn == 2, error is WriteUncertainException)
                if (failOn == 2) assertTrue(dev.isFaulted) else assertTrue(disk.closed)
            }
        }
    }

    @Test fun theFirstDifferenceCanBeBeyondOneMiBAndAtTheEndOfTheFirstWrite() {
        for (b in listOf(512, 4096)) for (mirror in listOf(false, true)) {
            val length = 1048576 + 3 * b
            val data = ByteArray(length).also { it[length - 1] = 22 }
            val disk = media(b, wraps = mirror)
            disk.covering(high * b + length).use { dev ->
                if (mirror) {
                    val error = assertThrows(WriteUncertainException::class.java) { dev.writeVerified(0, data) }
                    val change = error.cause as UnexpectedSectorChangeException
                    assertEquals(high * b + length - 1, change.byteOffset)
                    assertTrue(dev.isFaulted)
                } else {
                    dev.writeVerified(0, data)
                    assertFalse(dev.isFaulted)
                }
                assertEquals(listOf(b, 1048576, 2 * b, b), disk.highReads().map { it.dataLength })
                assertEquals(1, disk.flushCount)
                assertEquals(length, disk.commands.filter { it.opcode == Scsi.WRITE_16 }.sumOf { it.dataLength })
            }
        }
    }

    @Test fun anIdenticalOpeningPageDoesNotReadBeyondTheWrite() {
        for (b in listOf(512, 4096)) {
            val disk = media(b)
            disk.covering((high + 10000) * b).use { dev ->
                dev.writeVerifiedBatch(0, ByteArray(26 * b), 0, 26 * b)
                assertEquals(listOf(b, 25 * b), disk.highReads().map { it.dataLength })
                assertEquals(1, disk.flushCount)
                assertFalse(dev.isFaulted)
            }
        }
    }
}
