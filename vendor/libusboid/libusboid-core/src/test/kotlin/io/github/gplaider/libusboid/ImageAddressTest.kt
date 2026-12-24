package io.github.gplaider.libusboid

import java.io.IOException
import java.nio.ByteBuffer
import org.junit.Assert.*
import org.junit.Test

class ImageAddressTest {
    private val mib = 1048576
    private val high = 1L shl 32

    private fun medium(b: Int, count: Long = 256L * mib / b) =
        FakeUsbStoragePipe(lastBlockAddress = count - 1, reportedBlockSize = b)

    private fun FakeUsbStoragePipe.watch(length: Long, start: Long = 0L) =
        ScsiBlockDevice(this).apply { init(); enableImageAddressChecks(length, start) }

    private val FakeUsbStoragePipe.RecordedCommand.lba: Long
        get() = if (opcode == Scsi.READ_16 || opcode == Scsi.WRITE_16) ByteBuffer.wrap(cdb).getLong(2)
                else ByteBuffer.wrap(cdb).getInt(2).toLong() and 0xffffffffL
    private fun FakeUsbStoragePipe.reads() = commands.filter { it.opcode == Scsi.READ_10 || it.opcode == Scsi.READ_16 }
    private fun FakeUsbStoragePipe.writes() = commands.filter { it.opcode == Scsi.WRITE_10 || it.opcode == Scsi.WRITE_16 }

    @Test fun highestOffsetWithinTheSectorPaddedImageIsUsed() {
        for (b in listOf(512, 4096)) for (origin in listOf(0L, 19L)) {
            for (m in listOf(24, 32, 64, 120, 128)) for (tail in listOf(-1, 0, 1, b - 1, b)) {
                val n = m.toLong() * mib + tail
                if (n < 24L * mib) continue
                val media = medium(b)
                var distance = 1L
                while (distance * 2 * b < n) distance *= 2
                val observed = origin + distance
                media.watch(n, origin).use { dev ->
                    val data = ByteArray(b + 20).also { it[9 + b - 1] = 57 }
                    dev.writeVerified(origin, data, 9, b)
                    val last = origin + (n - 1) / b
                    val tailStart = maxOf(observed, last + 1L - 131072 / b)
                    val pre = if (observed == last) listOf(observed) else listOf(observed, tailStart)
                    assertEquals(pre + origin + pre, media.reads().map { it.lba })
                    val lens = if (observed == last) listOf(b) else listOf(b, (last + 1 - tailStart).toInt()*b)
                    assertEquals(lens + b + lens, media.reads().map { it.dataLength })
                    assertEquals(listOf(origin), media.writes().map { it.lba })
                    assertEquals(1, media.flushCount)
                    assertFalse(dev.isFaulted)
                    assertEquals(57.toByte(), media.getBlock(origin).last())
                    assertArrayEquals(ByteArray(b), media.getBlock(observed))
                }
            }
        }
    }

    @Test fun exactMirrorsStopOnTheFirstBatchWithNoFurtherIo() {
        for (b in listOf(512, 4096)) for (start in listOf(0L, 3L)) {
            for (capacity in listOf(1, 2, 4, 8, 16)) for (at in listOf(0, b, 8*b - 1)) {
                val media = medium(b)
                media.mapSector = { it % (capacity.toLong() * mib / b) }
                val data = ByteArray(8 * b + 19).also { it[7 + at] = 31 }
                media.watch(24L * mib, start).use { dev ->
                    val e = assertThrows(WriteUncertainException::class.java) {
                        dev.writeVerifiedBatch(start, data, 7, 8 * b)
                    }
                    assertEquals(start, e.lba)
                    assertEquals(8, e.blocks)
                    val reason = e.cause as UnexpectedSectorChangeException
                    assertEquals(start*b + 16L*mib + at, reason.byteOffset)
                    assertEquals(reason.byteOffset / b, reason.lba)
                    assertTrue(dev.isFaulted)
                    assertEquals(1, media.flushCount)
                    var pos = start
                    media.writes().forEach {
                        assertEquals(pos, it.lba)
                        pos += it.dataLength / b
                    }
                    assertEquals(start + 8, pos)
                    assertEquals(31.toByte(), media.getBlock(start + at / b)[at % b])
                    val before = media.commands.size
                    assertThrows(IOException::class.java) { dev.readBlocks(start, ByteArray(b)) }
                    assertThrows(IOException::class.java) { dev.writeVerified(start, ByteArray(b)) }
                    assertThrows(IOException::class.java) { dev.flush() }
                    assertEquals(before, media.commands.size)
                }
            }
        }
    }

    @Test fun noProbeForExcludedLengthsOrADifferentStartOrAnOverrun() {
        for (b in listOf(512, 4096)) for (n in listOf(-1L, 0L, 24L*mib-1, 256L*mib+1)) {
            val media = medium(b)
            media.watch(n).use { it.writeVerified(0L, ByteArray(b) { 7 }) }
            assertEquals(listOf(0L), media.reads().map { it.lba })
        }
        val media = medium(512)
        media.watch(24L*mib, 4L).use { dev ->
            dev.writeVerified(5L, ByteArray(512) { 9 })
            assertThrows(IllegalArgumentException::class.java) { dev.enableImageAddressChecks(24L*mib, -1L) }
            assertThrows(IllegalArgumentException::class.java) { dev.enableImageAddressChecks(24L*mib, dev.blockCount) }
        }
        assertEquals(listOf(5L), media.reads().map { it.lba })
    }

    @Test fun projectionStopsAtTheLastPaddedSectorAndNeverExtendsTheImage() {
        for (b in listOf(512, 4096)) for (tail in listOf(1, b, b+1, 4*b-1)) {
            val media = medium(b)
            val base = 32L * mib / b
            val blocks = (tail+b-1)/b
            val data = ByteArray(8*b).also { it[blocks*b] = 51 }
            media.watch(32L*mib + tail).use { it.writeVerifiedBatch(0, data, 0, data.size) }
            val probes = media.reads().filter { it.lba >= base }
            assertEquals(3*blocks*b, probes.sumOf { it.dataLength })
            assertTrue(probes.all { it.lba + it.dataLength/b <= base+blocks })
            assertEquals(1, media.flushCount)
        }
    }

    @Test fun errorsBeforeAndAfterTheFirstBatchHaveDifferentOutcomes() {
        for (n in 1..2) {
            val media = medium(512)
            media.watch(24L*mib).use { dev ->
                var probes = 0
                media.customCommandHandler = {
                    if (it.opcode == Scsi.READ_10 && it.lba == 16L*mib/512 && ++probes == n)
                        throw IOException("Lost observation")
                    null
                }
                val e = assertThrows(IOException::class.java) { dev.writeVerified(0, ByteArray(512) { 1 }) }
                assertEquals(n == 2, e is WriteUncertainException)
                assertEquals(n - 1, media.writes().size)
                assertEquals(n - 1, media.flushCount)
                assertEquals(n, probes)
                if (n == 1) assertTrue(media.closed) else assertTrue(dev.isFaulted)
                val done = media.commands.size
                assertThrows(IOException::class.java) { dev.flush() }
                assertEquals(done, media.commands.size)
            }
        }
    }

    @Test fun paddedHighTailIsIncludedWithoutOverflowingOrDuplicatingTheHighCheck() {
        for (b in listOf(512, 4096)) for (tail in listOf(1, b-1, b)) {
            val media = medium(b, high + 1)
            media.mapSector = { it % high }
            media.watch(high * b + tail).use { dev ->
                assertThrows(WriteUncertainException::class.java) { dev.writeVerified(0, ByteArray(b) { 9 }) }
                assertEquals(listOf(high, 0L, high), media.reads().map { it.lba })
            }
        }
        val media = medium(4096, high * 2)
        media.watch(Long.MAX_VALUE).use { dev ->
            dev.writeVerified(0L, ByteArray(4096) { 2 })
            assertEquals(listOf(high, 0L, high), media.reads().map { it.lba })
        }
    }

    @Test fun identicalContentsGiveNoEvidenceOfPlacement() {
        for (wrap in listOf(false, true)) {
            val media = medium(512)
            if (wrap) media.mapSector = { it % (16L*mib/512) }
            media.watch(24L*mib).use { dev ->
                dev.writeVerified(0L, ByteArray(4096))
                assertEquals(4096 + 2*131072, media.reads().filter { it.lba >= 16L*mib/512 }.sumOf { it.dataLength })
                assertEquals(1, media.flushCount)
                assertFalse(dev.isFaulted)
            }
        }
    }

    @Test fun aNonDividingCapacityCanEscapeTheOpeningObservation() {
        val media = medium(512)
        media.mapSector = { it % (20L*mib/512) }
        media.watch(24L*mib).use { dev ->
            dev.writeVerified(0L, ByteArray(512) { 11 })
            assertFalse(dev.isFaulted)
        }
        assertEquals(listOf(32768L, 48896L, 0L, 32768L, 48896L), media.reads().map { it.lba })
    }

    @Test fun finalSectorFindsAnAliasNotAlignedToThePower() {
        for (b in listOf(512, 4096)) {
            val total = 24L * mib
            val last = total / b - 1
            val media = medium(b)
            media.mapSector = { it % last }
            media.watch(total).use { dev ->
                val e = assertThrows(WriteUncertainException::class.java) {
                    dev.writeVerified(0L, ByteArray(b).also { it[b-1] = 81 })
                }
                val change = e.cause as UnexpectedSectorChangeException
                assertEquals(last, change.lba)
                assertEquals(total - 1L, change.byteOffset)
                assertEquals(1, media.flushCount)
                assertTrue(dev.isFaulted)
            }
        }
    }

    @Test fun secondObservationOnlyFollowsContiguousWritesAndNeverItsOwnTarget() {
        for (b in listOf(512, 4096)) for (action in 0..3) {
            val media = medium(b)
            media.watch(24L*mib).use { dev ->
                val monitor = HighLbaCheck(dev)
                val plan = HighLbaCheck.Opening(11, 27, 8, 34)
                val snapshot = monitor.capturePrefix(plan, ByteArray(4*b) { 5 }, 0, 4)
                val at = maxOf(27L, 35L - 131072/b)
                assertEquals(listOf(27L, at), snapshot.map { it.lba })
                monitor.verify(snapshot)
                assertNull(monitor.midpoint(15, 4))
                when (action) {
                    0 -> {
                        val later = checkNotNull(monitor.midpoint(19, 4))
                        assertEquals(at, later.lba)
                        media.blocks[34] = ByteArray(b).also { it[b-1] = 20 }
                        val problem = assertThrows(UnexpectedSectorChangeException::class.java) {
                            monitor.verify(listOf(later))
                        }
                        assertEquals(35L*b-1, problem.byteOffset)
                    }
                    1 -> assertNull(monitor.midpoint(20, 4))
                    2 -> assertNull(monitor.midpoint(19, 16))
                    3 -> assertNull(monitor.midpoint(18, 1))
                }
                assertNull(monitor.midpoint(19, 4))
            }
        }
    }

    @Test fun everyShorterModuloAddressOfTheEndFallsInTheFirstHalf() {
        for (n in listOf(6144, 6145, 8193, 49152, 49153, 245760, 245761)) {
            for (length in 1 until n) assertTrue((n - 1) % length < n / 2)
        }
    }

    @Test fun midpointFailureOnAContiguousImageStopsBeforeTheThirdWrite() {
        val b = 4096
        val media = medium(b)
        val size = 24L * mib
        val last = size / b - 1
        media.watch(size).use { dev ->
            val halfPage = ByteArray(6*mib) { 4 }
            dev.writeVerified(0L, halfPage, batchWrites = true)
            val count = halfPage.size / b
            assertEquals(1, media.flushCount)
            media.blocks[last] = ByteArray(b).also { it[21] = 18 }
            val e = assertThrows(WriteUncertainException::class.java) {
                dev.writeVerified(count.toLong(), halfPage, batchWrites = true)
            }
            assertEquals(count.toLong(), e.lba)
            assertEquals(count, e.blocks)
            assertEquals(last*b+21, (e.cause as UnexpectedSectorChangeException).byteOffset)
            assertEquals(2, media.flushCount)
            assertTrue(dev.isFaulted)
            val done = media.commands.size
            assertThrows(IOException::class.java) { dev.writeVerified(2L*count, halfPage, batchWrites = true) }
            assertEquals(done, media.commands.size)
        }
    }
}
